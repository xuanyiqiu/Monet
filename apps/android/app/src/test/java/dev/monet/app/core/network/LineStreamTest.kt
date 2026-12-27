package dev.monet.app.core.network

import java.io.BufferedReader
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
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
                        val length = Regex("(?i)content-length: (\\d+)").find(head)!!.groupValues[1].toInt()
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
                ids += it.id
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
    fun `a stream that ends without done fails after what arrived`() = runBlocking {
        serve({ _, out ->
            out.startStream()
            out.send(lineEvent("0"))
        })
        val ids = mutableListOf<String>()
        try {
            api().annotateLinesStream(request).collect { ids += it.id }
            fail("expected ApiException")
        } catch (e: ApiException) {
            assertNull(e.status)
        }
        assertEquals(listOf("0"), ids)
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

    @Test
    fun `the fake streams every line under its id`() = runBlocking {
        val lines = FakeMonetApi(latencyMs = 0).annotateLinesStream(
            AnnotateLinesRequest(listOf(LineInput("a", "这首歌真的yyds！"), LineInput("b", "x")), targetLang = Lang.EN),
        ).toList()
        assertEquals(listOf("a", "b"), lines.map { it.id })
        assertTrue(lines[0].translation.isNotEmpty())
    }
}
