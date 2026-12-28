package dev.monet.app.feature.lens

import dev.monet.app.R
import dev.monet.app.core.data.lines.JdbcSqlDb
import dev.monet.app.core.data.lines.LineDisk
import dev.monet.app.core.data.lines.LineIndex
import dev.monet.app.core.data.lines.LineValue
import dev.monet.app.core.data.lines.PackedDetails
import dev.monet.app.core.network.AnnotateLinesRequest
import dev.monet.app.core.network.AnnotateLinesResponse
import dev.monet.app.core.network.ApiException
import dev.monet.app.core.network.FakeMonetApi
import dev.monet.app.core.network.Lang
import dev.monet.app.core.network.LineAnnotation
import dev.monet.app.core.network.LineEvent
import dev.monet.app.core.network.MonetApi
import dev.monet.app.core.network.Problem
import dev.monet.app.core.network.SourceLang
import dev.monet.app.core.network.Token
import dev.monet.app.core.network.TokenKind
import dev.monet.app.core.ui.uiText
import dev.monet.app.feature.lens.capture.ReadingSession
import dev.monet.app.feature.lens.capture.ReadingUnit
import dev.monet.app.feature.lens.capture.SelRect
import java.io.File
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

private fun translated(id: String, text: String, translation: String = "en:$text") =
    LineAnnotation(id, text, Lang.ZH, translation, emptyList(), emptyList())

@OptIn(ExperimentalCoroutinesApi::class)
class LineTranslatorTest {
    @get:Rule val tmp = TemporaryFolder()

    /** One streamed request; the test feeds its lines. */
    private class Stream(val request: AnnotateLinesRequest) {
        val events = Channel<LineEvent>(Channel.UNLIMITED)
        var cancelled = false
        var open = true
        val texts get() = request.lines.map { it.text }
    }

    /** One plain `annotateLines` request. */
    private class Call(val request: AnnotateLinesRequest) {
        val answer = CompletableDeferred<AnnotateLinesResponse>()
        val texts get() = request.lines.map { it.text }
    }

    private class Api : MonetApi by FakeMonetApi(0) {
        val streams = mutableListOf<Stream>()
        val calls = mutableListOf<Call>()
        /** The status the streaming endpoint answers with, when it is not there. */
        var streamStatus: Int? = null
        var streamAttempts = 0
        var streamFailure: Exception? = null

        override fun annotateLinesStream(request: AnnotateLinesRequest): Flow<LineEvent> = flow {
            streamAttempts++
            streamFailure?.let { throw it }
            streamStatus?.let { throw ApiException(Problem(title = "No", status = it)) }
            val stream = Stream(request)
            streams += stream
            try {
                for (event in stream.events) emit(event)
            } catch (e: CancellationException) {
                stream.cancelled = true
                throw e
            } finally {
                stream.open = false
            }
        }

        override suspend fun annotateLines(request: AnnotateLinesRequest): AnnotateLinesResponse {
            val call = Call(request)
            calls += call
            return call.answer.await()
        }
    }

    private class Harness(val test: TestScope, file: File) {
        val api = Api()
        val support = StreamSupport()
        var now = 1_000_000_000L
        var lang = LineLang(Lang.EN, SourceLang.AUTO, "http://server")
        var session = ReadingSession(emptyList(), 1)
        var changes = 0
        val errors = mutableListOf<String>()
        val queries = mutableListOf<String>()
        val disk = LineDisk(file, { JdbcSqlDb(it, queries) })
        val index = LineIndex(disk, test.backgroundScope, StandardTestDispatcher(test.testScheduler), { now })
        val translator = LineTranslator(
            scope = test.backgroundScope,
            index = index,
            api = api,
            support = support,
            clock = { now },
            activeUnits = { session.active },
            onChanged = { changes++ },
            onError = { errors += it },
        )

        fun request(next: ReadingSession = session, contentBottom: Int = Int.MAX_VALUE) {
            session = next
            test.backgroundScope.launch { translator.request(next, lang, contentBottom) }
            test.runCurrent()
        }

        /** Lets grouped updates through. */
        fun settle() {
            test.advanceTimeBy(LineTranslator.PUBLISH_DELAY_MS + 1)
            test.runCurrent()
        }

        fun send(stream: Int, vararg texts: String, translation: (String) -> String = { "en:$it" }) {
            val s = api.streams[stream]
            texts.forEach { text ->
                val id = s.request.lines.first { it.text == text }.id
                s.events.trySend(LineEvent.Line(translated(id, text, translation(text))))
            }
            test.runCurrent()
        }

        fun done(stream: Int) {
            api.streams[stream].events.close()
            settle()
        }

        fun cut(stream: Int) {
            api.streams[stream].events.close(ApiException(null))
            settle()
        }

        fun chip(text: String) = translator.chip(text, lang)
    }

    private fun run(block: Harness.() -> Unit) = runTest {
        val harness = Harness(this, File(tmp.root, "index.db"))
        try {
            harness.block()
        } finally {
            harness.disk.close()
        }
    }

    /** Units 100 px apart, each one line 50 px high. */
    private fun session(texts: List<String>, linesPerStep: Int = 2, index: Int = 0) = ReadingSession(
        texts.mapIndexed { i, t -> ReadingUnit("u$i", t, SelRect(0, i * 100, 500, i * 100 + 50), 1) },
        linesPerStep,
        index,
    )

    private fun lines(range: IntRange) = range.map { "line$it" }
    private fun text(value: String) = ChipText.Text("en:$value")
    private val unreachable = ChipText.Unavailable(uiText(R.string.common_unreachable))

    @Test
    fun `a whole screen is one request, the active step first, then below, then above`() = run {
        request(session(lines(0..7), linesPerStep = 2, index = 4))
        assertEquals(1, api.streams.size)
        assertEquals(listOf("line4", "line5", "line6", "line7", "line0", "line1", "line2", "line3"), api.streams[0].texts)
        assertEquals("screen-ocr", api.streams[0].request.context?.app)
        // Every line is in the request: there is nothing to add to it.
        assertNull(api.streams[0].request.context?.surrounding)
        assertEquals(1, queries.count { it.startsWith("SELECT k, translation") })
        assertEquals(8, api.streams[0].request.lines.map { it.id }.toSet().size)
    }

    @Test
    fun `the surrounding text is only what the request leaves out`() = run {
        index.put(lang.key("known"), LineValue("k", null, now))
        request(session(listOf("first", "known", "last", "first。")))
        assertEquals(listOf("first", "last"), api.streams[0].texts)
        assertEquals("known", api.streams[0].request.context?.surrounding)
    }

    @Test
    fun `each line shows as it arrives`() = run {
        request(session(lines(0..3), linesPerStep = 4))
        assertEquals(ChipText.Loading, chip("line2"))
        send(0, "line2")
        assertEquals(text("line2"), chip("line2"))
        assertEquals(ChipText.Loading, chip("line0"))
    }

    @Test
    fun `updates close together are published once and unseen ones not at all`() = run {
        request(session(lines(0..9), linesPerStep = 4))
        val before = changes
        send(0, "line0", "line1", "line2")
        assertEquals(before, changes)
        settle()
        assertEquals(before + 1, changes)
        send(0, "line7", "line8")
        settle()
        assertEquals(before + 1, changes)
    }

    @Test
    fun `long screens are split at 50 lines and long lines cut at 500 characters`() = run {
        val long = "x".repeat(600)
        request(session(listOf(long) + lines(1..119)))
        assertEquals(listOf(50, 50), api.streams.map { it.texts.size })
        assertEquals(500, api.streams[0].texts[0].length)
        done(0)
        assertEquals(20, api.streams[2].texts.size)
    }

    @Test
    fun `the same line twice is sent once and shown in both places`() = run {
        request(session(listOf("好的", "再见", "好的。"), linesPerStep = 3))
        assertEquals(listOf("好的", "再见"), api.streams[0].texts)
        send(0, "好的")
        assertEquals(chip("好的"), chip("好的。"))
    }

    @Test
    fun `after a scroll only the new lines are asked and old answers still find their line`() = run {
        request(session(lines(0..5)))
        request(session(lines(3..8)))
        assertEquals(listOf("line6", "line7", "line8"), api.streams[1].texts)
        assertFalse(api.streams[0].cancelled)
        // line3 is now at the top; the first request's answer for it arrives late.
        send(0, "line3")
        assertEquals(text("line3"), chip("line3"))
        // Gone from the screen, still stored.
        send(0, "line0")
        assertEquals(text("line0"), chip("line0"))
    }

    @Test
    fun `rebuilt units and new positions find their answers by text`() = run {
        request(session(listOf("alpha", "beta")))
        request(session(listOf("new", "beta", "alpha")))
        assertEquals(listOf("new"), api.streams[1].texts)
        send(0, "beta", "alpha")
        assertEquals(text("alpha"), chip("alpha"))
        assertEquals(text("beta"), chip("beta"))
    }

    @Test
    fun `an answer for a language the user left is stored under it and not shown`() = run {
        request(session(lines(0..1)))
        val english = lang
        lang = lang.copy(target = Lang.ES)
        request()
        assertEquals(Lang.ES, api.streams[1].request.targetLang)
        val before = changes
        send(0, "line0")
        settle()
        assertEquals(before, changes)
        assertEquals(ChipText.Loading, chip("line0"))
        lang = english
        assertEquals(text("line0"), chip("line0"))
    }

    @Test
    fun `a third request cancels the one nobody is waiting for`() = run {
        request(session(listOf("a1", "a2")))
        request(session(listOf("b1", "b2")))
        assertFalse(api.streams[0].cancelled)
        request(session(listOf("b1", "c1")))
        assertTrue(api.streams[0].cancelled)
        assertFalse(api.streams[1].cancelled)
        assertEquals(listOf("c1"), api.streams[2].texts)
    }

    @Test
    fun `when both are still needed the older is cancelled and its visible lines asked again`() = run {
        request(session(listOf("a1", "a2")))
        request(session(listOf("a1", "a2", "b1")))
        request(session(listOf("a1", "b1", "c1")))
        assertTrue(api.streams[0].cancelled)
        assertFalse(api.streams[1].cancelled)
        assertEquals(listOf("a1", "c1"), api.streams[2].texts)
        assertEquals(2, api.streams.count { it.open })
    }

    @Test
    fun `a stream cut off halfway keeps what arrived and fails the rest that was seen`() = run {
        request(session(lines(0..5)))
        send(0, "line0", "line3")
        cut(0)
        assertEquals(text("line0"), chip("line0"))
        assertEquals(unreachable, chip("line1"))
        assertEquals(text("line3"), chip("line3"))
        // line4 was never on the card: forgotten, and asked again with the next step.
        assertEquals(ChipText.Loading, chip("line4"))
        request(session.next())
        assertEquals(listOf("line2", "line4", "line5"), api.streams[1].texts)
    }

    @Test
    fun `try again asks for the failed lines on screen`() = run {
        request(session(lines(0..1)))
        cut(0)
        request()
        assertEquals(1, api.streams.size)
        translator.forgetFailed(session.active, lang)
        request()
        assertEquals(lines(0..1), api.streams[1].texts)
    }

    @Test
    fun `a blank translation is a failure, retried after the throttle and never stored`() = run {
        request(session(lines(0..1)))
        send(0, "line0") { "" }
        send(0, "line1")
        done(0)
        assertEquals(ChipText.Unavailable(null), chip("line0"))
        assertEquals(null, index.peek(lang.key("line0")))
        now += 29_999
        request()
        assertEquals(1, api.streams.size)
        now += 1
        request()
        assertEquals(listOf("line0"), api.streams[1].texts)
    }

    @Test
    fun `lines a finished stream skipped do not stay loading`() = run {
        request(session(lines(0..1)))
        done(0)
        assertEquals(ChipText.Unavailable(null), chip("line0"))
    }

    @Test
    fun `a stale line shows at once while it is asked again, and stays when that fails`() = run {
        index.put(lang.key("line0"), LineValue("old", null, now - LineIndex.FRESH_FOR_MS - 1))
        request(session(listOf("line0")))
        assertEquals(listOf("line0"), api.streams[0].texts)
        assertEquals(ChipText.Text("old"), chip("line0"))
        cut(0)
        assertEquals(ChipText.Text("old"), chip("line0"))
    }

    @Test
    fun `a new answer replaces the stale one and is published`() = run {
        index.put(lang.key("line0"), LineValue("old", null, now - LineIndex.FRESH_FOR_MS - 1))
        request(session(listOf("line0")))
        val before = changes
        send(0, "line0")
        settle()
        assertEquals(text("line0"), chip("line0"))
        assertEquals(before + 1, changes)
    }

    @Test
    fun `lines cut off by the bottom edge are only asked when active`() = run {
        // The last unit ends at 350; with 50 px lines anything ending within 62 px of the edge is cut.
        request(session(lines(0..3), linesPerStep = 1), contentBottom = 380)
        assertEquals(lines(0..2), api.streams[0].texts)
        request(session(lines(0..3), linesPerStep = 1, index = 3), contentBottom = 380)
        assertEquals(listOf("line3"), api.streams[1].texts)
    }

    @Test
    fun `stop cancels every request and nothing is published afterwards`() = run {
        request(session(lines(0..119)))
        send(0, "line0")
        val before = changes
        translator.cancelAll()
        settle()
        assertTrue(api.streams.all { it.cancelled })
        assertEquals(2, api.streams.size)
        assertEquals(before, changes)
    }

    private fun Harness.signOut() {
        test.backgroundScope.launch { index.clear() }
        test.runCurrent()
    }

    @Test
    fun `signing out during a stream ends its lines as unavailable and stores nothing`() = run {
        request(session(lines(0..3), linesPerStep = 4))
        send(0, "line0")
        signOut()
        send(0, "line1", "line2")
        settle()

        lines(0..3).forEach { assertEquals(ChipText.Unavailable(null), chip(it)) }
        lines(0..3).forEach { assertNull(index.peek(lang.key(it))) }
        assertTrue(api.streams[0].cancelled)

        // Try again, signed in once more, asks for them all.
        translator.forgetFailed(session.active, lang)
        request()
        assertEquals(lines(0..3), api.streams[1].texts)
        assertEquals(ChipText.Loading, chip("line0"))
    }

    @Test
    fun `lines still on their way at a sign out are asked afresh by the next request`() = run {
        request(session(lines(0..1)))
        signOut()
        request()
        assertTrue(api.streams[0].cancelled)
        send(1, "line0")
        assertEquals(text("line0"), chip("line0"))
    }

    @Test
    fun `after a sign out nothing queued for the old screen is sent`() = run {
        olderServer()
        request(session(lines(0..23), linesPerStep = 24))
        signOut()
        answer(0)
        answer(1)
        assertEquals(2, api.calls.size)
        assertEquals(ChipText.Unavailable(null), chip("line20"))
        assertNull(index.peek(lang.key("line0")))
    }

    @Test
    fun `only the type of an unexpected failure is passed on`() = run {
        api.streamFailure = IllegalStateException("on screen: 秘密")
        request(session(listOf("秘密")))
        settle()
        assertEquals(listOf("java.lang.IllegalStateException"), errors)
    }

    @Test
    fun `an older server is asked in batches and remembered`() = run {
        api.streamStatus = 404
        request(session(lines(0..23), linesPerStep = 10))
        assertEquals(listOf(4, 6), api.calls.map { it.texts.size })
        // A small batch keeps the whole page as context.
        assertEquals(lines(0..23).joinToString(" "), api.calls[0].request.context?.surrounding)
        repeat(3) { i ->
            val call = api.calls[i]
            call.answer.complete(
                AnnotateLinesResponse(Lang.EN, call.request.lines.map { translated(it.id, it.text) }),
            )
            settle()
        }
        // The active step, then six of the next one and no more.
        assertEquals(lines(0..15), api.calls.flatMap { it.texts })
        assertEquals(text("line9"), chip("line9"))

        request(session(listOf("other"), linesPerStep = 10))
        assertEquals(1, api.streamAttempts)
        assertEquals(listOf("other"), api.calls.last().texts)
    }

    /** Puts the harness on a server already known to have no stream. */
    private fun Harness.olderServer() = support.markMissing(lang.server)

    private fun Harness.answer(call: Int) {
        val c = api.calls[call]
        c.answer.complete(AnnotateLinesResponse(Lang.EN, c.request.lines.map { translated(it.id, it.text) }))
        settle()
    }

    @Test
    fun `in batches, new active lines go ahead of a queued prefetch`() = run {
        olderServer()
        // 4 + 6 active lines fill both slots; the prefetch of 10..15 waits.
        request(session(lines(0..39), linesPerStep = 10))
        request(session.next().next())
        assertEquals(2, api.calls.size)
        answer(0)
        assertEquals(lines(20..23), api.calls[2].texts)
        answer(1)
        assertEquals(lines(24..29), api.calls[3].texts)
        assertTrue(api.calls.none { "line10" in it.texts })
    }

    @Test
    fun `in batches, a line asked again right after a cancel stays loading`() = run {
        olderServer()
        request(session(lines(0..1)))
        translator.cancelAll()
        // Before the cancelled coroutine has had a chance to resume.
        request()
        assertEquals(ChipText.Loading, chip("line0"))
        assertEquals(2, api.calls.size)
        answer(1)
        assertEquals(text("line0"), chip("line0"))
    }

    @Test
    fun `405 falls back too, and another server is still asked to stream`() = run {
        api.streamStatus = 405
        request(session(listOf("a")))
        assertEquals(1, api.calls.size)
        api.streamStatus = null
        lang = lang.copy(server = "http://other")
        request(session(listOf("b")))
        assertEquals(1, api.streams.size)
    }

    @Test
    fun `another failure does not fall back`() = run {
        api.streamStatus = 429
        request(session(listOf("a")))
        settle()
        assertTrue(api.calls.isEmpty())
        assertEquals(ChipText.Unavailable(dev.monet.app.core.ui.UiText.Raw("No")), chip("a"))
        assertFalse(support.isMissing(lang.server))
    }

    // ---- Word meanings -------------------------------------------------------------------------

    private fun words(id: String, text: String) = LineAnnotation(
        id, text, Lang.ZH, "en:$text",
        listOf(Token(text, TokenKind.WORD, "hǎo", "hao3"), Token("。", TokenKind.PUNCT)),
        emptyList(),
    )

    private fun Harness.sendWords(stream: Int, vararg texts: String) {
        val s = api.streams[stream]
        texts.forEach { text -> s.events.trySend(LineEvent.Line(words(s.id(text), text))) }
        test.runCurrent()
    }

    private fun Stream.id(text: String) = request.lines.first { it.text == text }.id

    private fun Harness.sendMeanings(stream: Int, text: String, meaning: String = "good") {
        val s = api.streams[stream]
        s.events.trySend(LineEvent.Glosses(s.id(text), listOf(meaning, null)))
        test.runCurrent()
    }

    private fun Harness.shown(text: String) = chip(text) as ChipText.Text
    private fun ChipText.Text.meaning() = details?.unpack()?.tokens?.first()?.gloss

    @Test
    fun `the meanings are asked for and join the line after its translation`() = run {
        request(session(listOf("好")))
        assertEquals(true, api.streams[0].request.glosses)
        sendWords(0, "好")
        assertTrue(shown("好").awaitingGlosses)
        assertNull(shown("好").meaning())
        assertEquals("hǎo", shown("好").details?.unpack()?.tokens?.first()?.pinyin)
        settle()
        val before = changes

        sendMeanings(0, "好")
        settle()
        assertEquals(before + 1, changes)
        assertEquals("good", shown("好").meaning())
        assertFalse(shown("好").awaitingGlosses)
        assertEquals("good", index.peek(lang.key("好"))?.details?.unpack()?.tokens?.first()?.gloss)
    }

    @Test
    fun `a stream that finishes without meanings leaves nothing waiting and is not asked again`() = run {
        request(session(listOf("好")))
        sendWords(0, "好")
        settle()
        val before = changes
        done(0)
        assertEquals(before + 1, changes)
        assertFalse(shown("好").awaitingGlosses)
        now += 3_600_000
        request()
        assertEquals(1, api.streams.size)
    }

    @Test
    fun `a stream that breaks after the translations fails nothing, and the meanings are asked for later`() = run {
        request(session(listOf("好", "坏")))
        sendWords(0, "好", "坏")
        cut(0)
        assertEquals("en:好", shown("好").value)
        assertFalse(shown("好").awaitingGlosses)
        request()
        assertEquals(1, api.streams.size)

        now += LineTranslator.RETRY_AFTER_MS
        request()
        assertEquals(listOf("好", "坏"), api.streams[1].texts)
        // Still the translation we had, never loading.
        assertEquals("en:好", shown("好").value)
        sendWords(1, "好")
        sendMeanings(1, "好")
        assertEquals("good", shown("好").meaning())
    }

    @Test
    fun `streams that only owe meanings do not count against the two in flight`() = run {
        request(session(listOf("a")))
        sendWords(0, "a")
        request(session(listOf("b")))
        sendWords(1, "b")
        request(session(listOf("c")))
        assertEquals(3, api.streams.size)
        request(session(listOf("d")))
        assertEquals(4, api.streams.size)
        // The first two are left to finish; only the two without translations are limited.
        assertFalse(api.streams[0].cancelled)
        assertFalse(api.streams[1].cancelled)
        sendMeanings(0, "a")
        assertEquals("good", shown("a").meaning())
    }

    @Test
    fun `no more than two streams are kept only for their meanings`() = run {
        listOf("a", "b", "c").forEachIndexed { i, text ->
            request(session(listOf(text)))
            sendWords(i, text)
        }
        assertTrue(api.streams[0].cancelled)
        assertFalse(api.streams[1].cancelled)
        assertFalse(api.streams[2].cancelled)
        // Dropped by us: its line may be asked for again at once.
        request(session(listOf("a")))
        assertEquals(listOf("a"), api.streams[3].texts)
    }

    @Test
    fun `a line waiting for meanings is not asked for twice, and stop cancels its stream`() = run {
        request(session(listOf("好")))
        sendWords(0, "好")
        request()
        assertEquals(1, api.streams.size)
        translator.cancelAll()
        test.runCurrent()
        assertTrue(api.streams[0].cancelled)
    }

    @Test
    fun `a stale line answered again keeps its meanings until the new ones arrive`() = run {
        val old = PackedDetails.of(words("0", "好"))!!.withGlosses(listOf("fine", null))
        index.put(lang.key("好"), LineValue("old", null, now - LineIndex.FRESH_FOR_MS - 1, old))
        request(session(listOf("好")))
        sendWords(0, "好")
        assertEquals("fine", shown("好").meaning())
        sendMeanings(0, "好")
        assertEquals("good", shown("好").meaning())
    }

    @Test
    fun `meanings that do not match the words are dropped`() = run {
        request(session(listOf("好")))
        sendWords(0, "好")
        val s = api.streams[0]
        s.events.trySend(LineEvent.Glosses(s.id("好"), listOf("one")))
        s.events.trySend(LineEvent.Glosses("nobody", listOf("one", null)))
        done(0)
        assertNull(shown("好").meaning())
    }

    @Test
    fun `an older server without a stream is not asked for meanings, again or ever`() = run {
        olderServer()
        request(session(listOf("好")))
        assertNull(api.calls[0].request.glosses)
        api.calls[0].answer.complete(AnnotateLinesResponse(Lang.EN, listOf(words("0", "好"))))
        settle()
        assertFalse(shown("好").awaitingGlosses)
        now += 3_600_000
        request()
        assertEquals(1, api.calls.size)
    }

    @Test
    fun `fake answers are kept apart from real ones`() = run {
        val real = lang.key("hola")
        assertTrue(lang.copy(server = LineLang.FAKE_SERVER).key("hola") != real)
        assertEquals(real, lang.copy(server = "http://other").key("hola"))
    }
}
