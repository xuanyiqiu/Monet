package dev.monet.app.feature.lens

import dev.monet.app.R
import dev.monet.app.core.network.AnnotateLinesRequest
import dev.monet.app.core.network.AnnotateLinesResponse
import dev.monet.app.core.network.ApiException
import dev.monet.app.core.network.Lang
import dev.monet.app.core.network.LineAnnotation
import dev.monet.app.core.network.SourceLang
import dev.monet.app.core.ui.uiText
import dev.monet.app.feature.lens.capture.LINES_ALL
import dev.monet.app.feature.lens.capture.ReadingSession
import dev.monet.app.feature.lens.capture.ReadingUnit
import dev.monet.app.feature.lens.capture.SelRect
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LineTranslatorTest {

    private class Call(val request: AnnotateLinesRequest) {
        val answer = CompletableDeferred<AnnotateLinesResponse>()
        var cancelled = false
        val texts get() = request.lines.map { it.text }

        fun succeed(blank: Set<String> = emptySet()) {
            answer.complete(
                AnnotateLinesResponse(
                    request.targetLang,
                    request.lines.map {
                        val translation = if (it.text in blank) "" else "en:${it.text}"
                        LineAnnotation(it.id, it.text, Lang.ZH, translation, emptyList(), emptyList())
                    },
                ),
            )
        }

        fun fail() {
            answer.completeExceptionally(ApiException(null))
        }
    }

    private class Harness(scope: CoroutineScope, private val test: TestScope) {
        val calls = mutableListOf<Call>()
        var session = ReadingSession(emptyList(), 1)
        var target = Lang.EN
        var changes = 0
        val store = TranslationStore({ 0L })
        val translator = LineTranslator(
            scope = scope,
            store = store,
            annotateLines = { request ->
                val call = Call(request)
                calls += call
                try {
                    call.answer.await()
                } catch (e: kotlin.coroutines.cancellation.CancellationException) {
                    call.cancelled = true
                    throw e
                }
            },
            activeUnits = { session.active },
            onChanged = { changes++ },
        )

        fun request(next: ReadingSession = session) {
            session = next
            translator.request(session, target, SourceLang.AUTO)
            test.runCurrent()
        }

        fun newPage(next: ReadingSession) {
            session = next
            translator.onPageChanged(next.units)
            request()
        }

        fun succeed(i: Int, blank: Set<String> = emptySet()) {
            calls[i].succeed(blank)
            test.runCurrent()
        }

        fun fail(i: Int) {
            calls[i].fail()
            test.runCurrent()
        }

        fun settle() = test.runCurrent()

        fun chip(text: String) = store.get(text, target, SourceLang.AUTO)
    }

    private fun run(block: Harness.() -> Unit) = runTest { Harness(backgroundScope, this).block() }

    private fun session(texts: List<String>, linesPerStep: Int, index: Int = 0) =
        ReadingSession(texts.mapIndexed { i, t -> ReadingUnit("u$i", t, SelRect(0, i, 1, i + 1), 1) }, linesPerStep, index)

    private fun lines(range: IntRange) = range.map { "line$it" }

    private val unreachable = ChipText.Unavailable(uiText(R.string.common_unreachable))

    @Test
    fun activeLinesAreAskedAloneAndPublishedWhilePrefetchIsPending() = run {
        request(session(lines(0..23), 2))
        assertEquals(listOf("line0", "line1"), calls[0].texts)
        assertEquals("screen-ocr", calls[0].request.context?.app)
        assertTrue(calls[0].request.context!!.surrounding!!.contains("line23"))
        val before = changes
        succeed(0)
        assertEquals(ChipText.Text("en:line0"), chip("line0"))
        assertEquals(ChipText.Text("en:line1"), chip("line1"))
        assertEquals(before + 1, changes)
        assertEquals(ChipText.Loading, chip("line2"))
    }

    @Test
    fun linesBeyondThePrefetchWindowAreNotRequested() = run {
        request(session(lines(0..23), 2))
        succeed(0)
        succeed(1)
        assertEquals(listOf(listOf("line0", "line1"), listOf("line2", "line3")), calls.map { it.texts })
        assertNull(chip("line4"))
    }

    @Test
    fun aLargeStepIsPrefetchedSixLinesAtMost() = run {
        request(session(lines(0..23), 10))
        succeed(0)
        succeed(1)
        succeed(2)
        assertEquals(listOf(4, 6, 6), calls.map { it.texts.size })
        assertEquals(lines(10..15), calls[2].texts)
    }

    @Test
    fun atMostTwoRequestsRunAndBatchesKeepReadingOrder() = run {
        request(session(lines(0..23), LINES_ALL))
        assertEquals(2, calls.size)
        var done = 0
        while (done < calls.size) {
            succeed(done)
            done++
            assertTrue(calls.count { !it.answer.isCompleted } <= 2)
        }
        assertEquals(listOf(4, 6, 6, 6, 2), calls.map { it.texts.size })
        assertEquals(lines(0..23), calls.flatMap { it.texts })
    }

    @Test
    fun steppingPutsNewActiveLinesAheadOfAQueuedPrefetch() = run {
        // 4 + 6 active lines fill both slots; the prefetch of 10..19 waits.
        request(session(lines(0..39), 10))
        request(session.next().next())
        assertEquals(2, calls.size)
        succeed(0)
        assertEquals(lines(20..23), calls[2].texts)
        succeed(1)
        assertEquals(lines(24..29), calls[3].texts)
        assertNull(chip("line10"))
    }

    @Test
    fun aFailedPrefetchIsForgottenAndAskedAgainOnStep() = run {
        request(session(lines(0..5), 2))
        succeed(0)
        fail(1)
        assertNull(chip("line2"))
        assertNull(chip("line3"))
        request(session.next())
        assertEquals(listOf("line2", "line3"), calls[2].texts)
    }

    @Test
    fun aBlankPrefetchAnswerIsForgotten() = run {
        request(session(lines(0..5), 2))
        succeed(1, blank = setOf("line2"))
        assertNull(chip("line2"))
        assertEquals(ChipText.Text("en:line3"), chip("line3"))
    }

    @Test
    fun aFailedActiveBatchMarksOnlyItsOwnLines() = run {
        request(session(lines(0..9), LINES_ALL))
        fail(0)
        succeed(1, blank = setOf("line5"))
        lines(0..3).forEach { assertEquals(unreachable, chip(it)) }
        assertEquals(ChipText.Text("en:line4"), chip("line4"))
        assertEquals(ChipText.Unavailable(null), chip("line5"))
    }

    @Test
    fun aPrefetchThatFailsAfterItsLineBecameActiveShowsUnavailable() = run {
        request(session(lines(0..5), 2))
        request(session.next())
        fail(1)
        assertEquals(unreachable, chip("line2"))
        assertEquals(unreachable, chip("line3"))
    }

    @Test
    fun aPageChangeCancelsOnlyRequestsWithNoLineLeft() = run {
        request(session(lines(0..5), 2))
        // line0 survives the scroll, the prefetched line2 and line3 do not.
        newPage(session(listOf("line0", "new0", "new1", "new2"), 2))
        assertEquals(false, calls[0].cancelled)
        assertEquals(true, calls[1].cancelled)
        assertNull(chip("line2"))
        assertNull(chip("line3"))
        // line0 is still in flight, so only the new line is asked for.
        assertEquals(listOf("new0"), calls[2].texts)
        succeed(0)
        assertEquals(ChipText.Text("en:line0"), chip("line0"))
    }

    @Test
    fun aPageChangeDropsQueuedLinesOfTheOldPage() = run {
        request(session(lines(0..23), LINES_ALL))
        newPage(session(listOf("other0", "other1"), 2))
        assertTrue(calls[0].cancelled && calls[1].cancelled)
        assertEquals(listOf("other0", "other1"), calls[2].texts)
        succeed(2)
        assertEquals(3, calls.size)
        lines(0..23).forEach { assertNull(chip(it)) }
    }

    @Test
    fun stopCancelsEverythingAndLeavesNothingLoading() = run {
        request(session(lines(0..23), LINES_ALL))
        translator.cancelAll()
        settle()
        assertTrue(calls.all { it.cancelled })
        assertEquals(2, calls.size)
        lines(0..23).forEach { assertNull(chip(it)) }
    }

    @Test
    fun aLineAskedAgainRightAfterACancelStaysLoading() = run {
        request(session(lines(0..1), 2))
        translator.cancelAll()
        // Before the cancelled coroutine has had a chance to resume.
        request()
        assertEquals(ChipText.Loading, chip("line0"))
        assertEquals(2, calls.size)
    }

    @Test
    fun duplicateTextsAreRequestedOnce() = run {
        request(session(listOf("Hello!", "hello", "bye", "HELLO", "Bye."), 2))
        assertEquals(listOf("Hello!"), calls[0].texts)
        assertEquals(listOf("bye"), calls[1].texts)
        request()
        assertEquals(2, calls.size)
    }

    @Test
    fun retryAsksAgainForFailedLinesButNotForThoseInFlight() = run {
        request(session(lines(0..9), LINES_ALL))
        fail(0)
        translator.forgetFailed(session.active, target, SourceLang.AUTO)
        request()
        succeed(1)
        assertEquals(lines(0..3), calls[2].texts)
        assertEquals(3, calls.size)
    }

    @Test
    fun aLanguageChangeDoesNotMixAnswers() = run {
        request(session(lines(0..1), 2))
        target = Lang.ES
        request()
        assertTrue(calls[0].cancelled)
        assertEquals(Lang.ES, calls[1].request.targetLang)
        succeed(1)
        assertEquals(ChipText.Text("en:line0"), chip("line0"))
        assertNull(store.get("line0", Lang.EN, SourceLang.AUTO))
    }
}
