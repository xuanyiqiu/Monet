package dev.monet.app.feature.lens

import dev.monet.app.R
import dev.monet.app.core.network.AnnotateLinesRequest
import dev.monet.app.core.network.AnnotateLinesResponse
import dev.monet.app.core.network.AnnotationContext
import dev.monet.app.core.network.ApiException
import dev.monet.app.core.network.Lang
import dev.monet.app.core.network.LineInput
import dev.monet.app.core.network.SourceLang
import dev.monet.app.core.ui.UiText
import dev.monet.app.core.ui.uiText
import dev.monet.app.feature.detail.underlineStyle
import dev.monet.app.feature.lens.capture.ReadingSession
import dev.monet.app.feature.lens.capture.ReadingUnit
import dev.monet.app.feature.lens.capture.matchKey
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Asks for the translations of a reading, the lines on screen first: the active units go out in
 * small batches, then only the next step's units. The server answers a request when all of it is
 * done, so a small request is what makes the visible lines fast. At most [MAX_IN_FLIGHT] requests
 * run at once, and every batch is published as soon as it returns.
 *
 * Results go into [store]; [onChanged] says it is worth reading again.
 *
 * Not thread-safe: call every method, and run [scope], on one thread (the main dispatcher).
 */
internal class LineTranslator(
    private val scope: CoroutineScope,
    private val store: TranslationStore,
    private val annotateLines: suspend (AnnotateLinesRequest) -> AnnotateLinesResponse,
    /** The units on screen at this moment; decides how a late failure is shown. */
    private val activeUnits: () -> List<ReadingUnit>,
    private val onChanged: () -> Unit,
    private val onError: (Exception) -> Unit = {},
) {
    private class Batch(
        val units: List<ReadingUnit>,
        val target: Lang,
        val source: SourceLang,
        val surrounding: String,
        /** Whether these lines were on screen when the batch was planned; false for a prefetch. */
        val active: Boolean,
    ) {
        var job: Job? = null
    }

    private val queue = ArrayDeque<Batch>()
    private val inFlight = mutableListOf<Batch>()

    /**
     * Plans what [session] needs now. Whatever was still waiting is replaced, so lines the user has
     * stepped past are never sent and newly active ones go ahead of an older prefetch. Lines already
     * in flight, translated, or failed too recently are skipped.
     */
    fun request(session: ReadingSession, target: Lang, source: SourceLang) {
        dropQueue()
        // Answers in another language pair are of no use to the lines on screen.
        inFlight.filter { it.target != target || it.source != source }.forEach(::cancel)

        val seen = HashSet<String>()
        fun needed(units: List<ReadingUnit>) =
            units.filter { store.needsRequest(it.text, target, source) && seen.add(matchKey(it.text)) }

        val active = needed(session.active)
        val prefetch = needed(session.upcoming().take(MAX_PREFETCH_LINES))
        if (active.isNotEmpty() || prefetch.isNotEmpty()) {
            val surrounding = session.units.joinToString(" ") { it.text }.take(MAX_CONTEXT_CHARS)
            fun enqueue(units: List<ReadingUnit>, onScreen: Boolean) {
                units.forEach { store.put(it.text, target, source, ChipText.Loading) }
                queue.add(Batch(units, target, source, surrounding, onScreen))
            }
            if (active.isNotEmpty()) {
                enqueue(active.take(FIRST_BATCH_LINES), true)
                active.drop(FIRST_BATCH_LINES).chunked(MAX_BATCH_LINES).forEach { enqueue(it, true) }
            }
            if (prefetch.isNotEmpty()) enqueue(prefetch, false)
            pump()
        }
        onChanged()
    }

    /** Forgets the failures among [units], so the next [request] asks again. Lines in flight stay. */
    fun forgetFailed(units: List<ReadingUnit>, target: Lang, source: SourceLang) {
        units.forEach {
            if (store.get(it.text, target, source) is ChipText.Unavailable) store.forget(it.text, target, source)
        }
    }

    /**
     * A new read replaced the page: drops what was waiting, and cancels the requests that have no
     * line left on [units]. The caller then calls [request] for the new page.
     */
    fun onPageChanged(units: List<ReadingUnit>) {
        dropQueue()
        val page = units.mapTo(HashSet()) { matchKey(it.text) }
        inFlight.filter { batch -> batch.units.none { matchKey(it.text) in page } }.forEach(::cancel)
    }

    fun cancelAll() {
        dropQueue()
        inFlight.toList().forEach(::cancel)
    }

    private fun dropQueue() {
        queue.forEach(::forgetLoading)
        queue.clear()
    }

    private fun cancel(batch: Batch) {
        // Cleaned up here, not when the coroutine resumes: by then the lines may have been asked for again.
        abandon(batch)
        batch.job?.cancel()
    }

    private fun abandon(batch: Batch) {
        if (inFlight.remove(batch)) forgetLoading(batch)
    }

    private fun forgetLoading(batch: Batch) {
        batch.units.forEach {
            if (store.get(it.text, batch.target, batch.source) == ChipText.Loading) {
                store.forget(it.text, batch.target, batch.source)
            }
        }
    }

    private fun pump() {
        while (inFlight.size < MAX_IN_FLIGHT) {
            val batch = queue.removeFirstOrNull() ?: return
            inFlight.add(batch)
            // Lazy, so the job is known before anything runs, even on an immediate dispatcher.
            val job = scope.launch(start = CoroutineStart.LAZY) { send(batch) }
            batch.job = job
            job.start()
        }
    }

    private suspend fun send(batch: Batch) {
        try {
            val response = annotateLines(
                AnnotateLinesRequest(
                    lines = batch.units.map { LineInput(it.id, it.text.take(MAX_LINE_CHARS)) },
                    targetLang = batch.target,
                    sourceLang = batch.source,
                    context = AnnotationContext(surrounding = batch.surrounding, app = SCREEN_OCR_HINT),
                ),
            )
            if (batch !in inFlight) return
            complete(batch, response)
        } catch (e: CancellationException) {
            abandon(batch)
            throw e
        } catch (e: ApiException) {
            if (batch !in inFlight) return
            val note = if (e.isOffline) uiText(R.string.common_unreachable) else e.problem?.title?.let { UiText.Raw(it) }
            fail(batch, batch.units, note)
        } catch (e: Exception) {
            if (batch !in inFlight) return
            onError(e)
            fail(batch, batch.units, null)
        }
        inFlight.remove(batch)
        pump()
        onChanged()
    }

    private fun complete(batch: Batch, response: AnnotateLinesResponse) {
        val byId = response.lines.associateBy { it.id }
        val unanswered = batch.units.filter { unit ->
            val line = byId[unit.id]
            if (line == null || line.translation.isBlank()) {
                true
            } else {
                val hint = line.expressions.firstOrNull()?.kind?.underlineStyle()
                store.put(unit.text, batch.target, batch.source, ChipText.Text(line.translation, hint))
                false
            }
        }
        // Anything the server skipped must not stay "loading" forever.
        fail(batch, unanswered, null)
    }

    /**
     * A line that is (or was, when sent) on screen says it is unavailable. A prefetched line nobody
     * has seen is forgotten instead, so stepping onto it asks again.
     */
    private fun fail(batch: Batch, units: List<ReadingUnit>, note: UiText?) {
        val onScreen = activeUnits().mapTo(HashSet()) { matchKey(it.text) }
        units.forEach {
            if (batch.active || matchKey(it.text) in onScreen) {
                store.put(it.text, batch.target, batch.source, ChipText.Unavailable(note))
            } else {
                store.forget(it.text, batch.target, batch.source)
            }
        }
    }

    companion object {
        const val MAX_IN_FLIGHT = 2
        const val FIRST_BATCH_LINES = 4
        const val MAX_BATCH_LINES = 6
        const val MAX_PREFETCH_LINES = 6
        const val MAX_LINE_CHARS = 500
        const val MAX_CONTEXT_CHARS = 1_800

        /** Tells the API the text was read off the screen, so it can allow for OCR slips. */
        const val SCREEN_OCR_HINT = "screen-ocr"
    }
}
