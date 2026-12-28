package dev.monet.app.core.network

import dev.monet.app.core.auth.AuthException
import java.io.BufferedReader
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** The streaming call against a socket on this machine. */
class LineStreamTest {
    private val server = ServerSocket(0, 10, InetAddress.getLoopbackAddress())
    private val url = "http://127.0.0.1:${server.localPort}"
    private val heads = LinkedBlockingQueue<String>()

    @After fun close() = server.close()

    private fun serve(vararg handlers: (BufferedReader, OutputStream) -> Unit) {
        thread(isDaemon = true) {
            handlers.forEach { handler ->
                val socket: Socket = server.accept()
                thread(isDaemon = true) {
                    socket.use {
                        val input = it.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                        val head = generateSequence { input.readLine() }.takeWhile { line -> line.isNotEmpty() }.joinToString("\n")
                        val length = Regex("(?i)content-length: (\\d+)").find(head)?.groupValues?.get(1)?.toInt() ?: 0 // a GET has none
                        repeat(length) { input.read() }
                        heads.add(head)
                        handler(input, it.getOutputStream())
                    }
                }
            }
        }
    }

    private fun OutputStream.send(text: String) {
        write(text.toByteArray())
        flush()
    }

    private fun OutputStream.startStream() = send("HTTP/1.1 200 OK\r\nContent-Type: application/x-ndjson\r\nConnection: close\r\n\r\n")

    private fun lineEvent(id: String) =
        """{"type":"line","line":{"id":"$id","text":"t","source_lang":"zh","translation":"T$id","tokens":[],"expressions":[]}}""" + "\n"

    private val done = """{"type":"done"}""" + "\n"
    private val request = AnnotateLinesRequest(listOf(LineInput("0", "t")), targetLang = Lang.EN)

    private fun api(token: () -> String = { "tok" }, renew: (() -> String?)? = null) = RemoteMonetApi(url, token, renew)

    @Test
    fun `lines arrive while the server is still sending`() = runBlocking {
        val received = CountDownLatch(1)
        serve({ _, out ->
            out.startStream()
            out.send(lineEvent("0"))
            // The second line is only sent once the first has been delivered.
            if (received.await(5, TimeUnit.SECONDS)) {
                out.send("""{"type":"ping","line":7}""" + "\n\n" + lineEvent("1") + done)
            }
        })
        val ids = mutableListOf<String>()
        withTimeout(10_000) {
            api().annotateLinesStream(request).collect {
                ids += (it as LineEvent.Line).line.id
                received.countDown()
            }
        }
        assertEquals(listOf("0", "1"), ids)
        val head = heads.take()
        assertTrue(head.startsWith("POST /v1/annotate/lines/stream "))
        assertTrue(head.contains("Authorization: Bearer tok"))
        assertTrue(head.contains("Accept-Encoding: identity"))
        assertTrue(head.contains("Accept: application/x-ndjson"))
    }

    @Test
    fun `meanings are read, the flag is sent and unknown events are skipped`() = runBlocking {
        serve({ _, out ->
            out.startStream()
            out.send(lineEvent("0"))
            out.send("""{"type":"later","line":"not a line"}""" + "\n")
            out.send("""{"type":"glosses","glosses":{"id":"0","glosses":["one",null]}}""" + "\n")
            out.send("""{"type":"glosses","glosses":{"id":"1","glosses":[],"expressions":["mejor",null]}}""" + "\n" + done)
        })
        val events = api().annotateLinesStream(request.copy(glosses = true)).toList()
        assertEquals(3, events.size)
        assertEquals(LineEvent.Glosses("0", listOf("one", null), emptyList()), events[1])
        assertEquals(LineEvent.Glosses("1", emptyList(), listOf("mejor", null)), events[2])
    }

    @Test
    fun `a stream that ends without done fails after what arrived`() = runBlocking {
        serve({ _, out ->
            out.startStream()
            out.send(lineEvent("0"))
        })
        val ids = mutableListOf<String>()
        try {
            api().annotateLinesStream(request).collect { ids += (it as LineEvent.Line).line.id }
            fail("expected ApiException")
        } catch (e: ApiException) {
            assertNull(e.status)
        }
        assertEquals(listOf("0"), ids)
    }

    @Test
    fun `a row that cannot be read does not put its text in the error`() = runBlocking {
        serve({ _, out ->
            out.startStream()
            out.send("""{"type":"line","line":{"id":"0","text":"private words" oops""" + "\n")
        })
        try {
            api().annotateLinesStream(request).toList()
            fail("expected a failure")
        } catch (e: Exception) {
            val told = generateSequence<Throwable>(e) { it.cause }.joinToString { it.toString() }
            assertTrue(told, "private words" !in told)
            assertTrue(told, "Unreadable stream row" in told)
        }
    }

    @Test
    fun `cancelling the collector closes the connection`() = runBlocking {
        val closed = CountDownLatch(1)
        serve({ input, out ->
            out.startStream()
            out.send(lineEvent("0"))
            runCatching { input.read() }
            closed.countDown()
        })
        withTimeout(10_000) { api().annotateLinesStream(request).first() }
        assertTrue(withContext(Dispatchers.IO) { closed.await(5, TimeUnit.SECONDS) })
    }

    @Test
    fun `an error status is an ApiException with it`() = runBlocking {
        serve({ _, out -> out.send("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n") })
        try {
            api().annotateLinesStream(request).toList()
            fail("expected ApiException")
        } catch (e: ApiException) {
            assertEquals(404, e.status)
        }
    }

    @Test
    fun `a 401 is retried once with a renewed token`() = runBlocking {
        val unauthorized = "HTTP/1.1 401 Unauthorized\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
        var token = "old"
        serve(
            { _, out -> out.send(unauthorized) },
            { _, out ->
                out.startStream()
                out.send(done)
            },
        )
        api({ token }, { "new".also { token = it } }).annotateLinesStream(request).toList()
        assertTrue(heads.take().contains("Bearer old"))
        assertTrue(heads.take().contains("Bearer new"))
    }

    // ---- A token that cannot be had ------------------------------------------------------------
    // Retrofit's suspend calls and the stream are both enqueued: what the interceptor or the
    // authenticator throws there must reach the caller, not OkHttp's thread.

    private val unauthorized = "HTTP/1.1 401 Unauthorized\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
    private val refused = AuthException(AuthException.Kind.NETWORK, "Could not reach the server")

    /** Runs [call] with OkHttp on threads of our own and returns (what it threw, what escaped on them). */
    private fun failureOf(
        token: () -> String = { "tok" },
        renew: (() -> String?)? = null,
        call: suspend (RemoteMonetApi) -> Unit,
    ): Pair<Throwable?, List<Throwable>> {
        val escaped = CopyOnWriteArrayList<Throwable>()
        val threads = CopyOnWriteArrayList<Thread>()
        val pool = Executors.newCachedThreadPool { task ->
            Thread(task).also {
                it.isDaemon = true
                it.setUncaughtExceptionHandler { _, e -> escaped += e }
                threads += it
            }
        }
        val client = OkHttpClient.Builder().dispatcher(Dispatcher(pool)).build()
        val thrown = runBlocking {
            runCatching { withTimeout(10_000) { call(RemoteMonetApi(url, token, renew, client)) } }.exceptionOrNull()
        }
        // A thread that rethrows dies doing it: wait for them all before looking.
        pool.shutdown()
        threads.forEach { it.join(5_000) }
        return thrown to escaped
    }

    private fun assertOffline(result: Pair<Throwable?, List<Throwable>>) {
        val (thrown, escaped) = result
        assertEquals(emptyList<Throwable>(), escaped)
        assertTrue("$thrown", thrown is ApiException && thrown.isOffline)
        assertTrue(generateSequence(thrown) { it.cause }.any { it === refused || it.message == refused.message })
    }

    private val ordinary: suspend (RemoteMonetApi) -> Unit = { it.health() }
    private val streamed: suspend (RemoteMonetApi) -> Unit = { it.annotateLinesStream(request).toList() }

    @Test
    fun `no token for an ordinary call is a failure of that call`() =
        assertOffline(failureOf(token = { throw refused }, call = ordinary))

    @Test
    fun `no token for a stream is a failure of that stream`() =
        assertOffline(failureOf(token = { throw refused }, call = streamed))

    @Test
    fun `a token that cannot be renewed fails an ordinary call`() {
        serve({ _, out -> out.send(unauthorized) })
        assertOffline(failureOf(renew = { throw refused }, call = ordinary))
    }

    @Test
    fun `a token that cannot be renewed fails a stream`() {
        serve({ _, out -> out.send(unauthorized) })
        assertOffline(failureOf(renew = { throw refused }, call = streamed))
    }

    @Test
    fun `a session the server ended is still a 401`() {
        serve({ _, out -> out.send(unauthorized) })
        // What `accessToken` answers once it has cleared an ended session: no token at all.
        val (thrown, escaped) = failureOf(token = { "" }, renew = { null }, call = streamed)
        assertEquals(emptyList<Throwable>(), escaped)
        assertEquals(401, (thrown as ApiException).status)
    }

    @Test
    fun `the fake sends the meanings after the lines, only when asked`() = runBlocking {
        val request = AnnotateLinesRequest(listOf(LineInput("a", "这首歌真的yyds！"), LineInput("b", "x")), targetLang = Lang.EN)
        val events = FakeMonetApi(latencyMs = 0).annotateLinesStream(request.copy(glosses = true)).toList()
        assertEquals(3, events.size)
        val line = (events[0] as LineEvent.Line).line
        assertTrue(line.tokens.all { it.gloss == null })
        val meanings = events[2] as LineEvent.Glosses
        assertEquals("a", meanings.id)
        assertEquals(line.tokens.size, meanings.glosses.size)
        assertEquals("song", meanings.glosses[2])
        assertEquals(listOf("the greatest of all time"), meanings.expressions)
    }

    @Test
    fun `the fake streams every line under its id`() = runBlocking {
        val lines = FakeMonetApi(latencyMs = 0).annotateLinesStream(
            AnnotateLinesRequest(listOf(LineInput("a", "这首歌真的yyds！"), LineInput("b", "x")), targetLang = Lang.EN),
        ).toList().map { (it as LineEvent.Line).line }
        assertEquals(listOf("a", "b"), lines.map { it.id })
        assertTrue(lines[0].translation.isNotEmpty())
    }
}
