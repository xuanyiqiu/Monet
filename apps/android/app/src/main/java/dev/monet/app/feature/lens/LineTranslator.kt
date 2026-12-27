package dev.monet.app.feature.lens

import dev.monet.app.R
import dev.monet.app.core.data.lines.LineIndex
import dev.monet.app.core.data.lines.LineKey
import dev.monet.app.core.data.lines.LineValue
import dev.monet.app.core.data.lines.PackedDetails
import dev.monet.app.core.data.lines.lineKey
import dev.monet.app.core.network.AnnotateLinesRequest
import dev.monet.app.core.network.AnnotationContext
import dev.monet.app.core.network.ApiException
import dev.monet.app.core.network.Lang
import dev.monet.app.core.network.LineAnnotation
import dev.monet.app.core.network.LineEvent
import dev.monet.app.core.network.LineInput
import dev.monet.app.core.network.MonetApi
import dev.monet.app.core.network.SourceLang
import dev.monet.app.core.ui.UiText
import dev.monet.app.core.ui.uiText
import dev.monet.app.feature.detail.underlineStyle
import dev.monet.app.feature.lens.capture.ReadingSession
import dev.monet.app.feature.lens.capture.ReadingUnit
import dev.monet.app.feature.lens.capture.WRAPPED_GAP_FACTOR
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** What a line is translated into, and by which server ([FAKE_SERVER] for the debug fake). */
internal data class LineLang(val target: Lang, val source: SourceLang, val server: String = "") {
    fun key(text: String): LineKey = lineKey(text, target, source, if (server == FAKE_SERVER) FAKE_SERVER else "")

    companion object {
        const val FAKE_SERVER = "fake"
    }
}

/** Servers found to have no streaming endpoint; kept for as long as the app runs. */
class StreamSupport {
    private val without = HashSet<String>()

    @Synchronized
    fun isMissing(server: String): Boolean = server in without

    @Synchronized
    fun markMissing(server: String) {
        without.add(server)
    }
}

/** A block that reaches the bottom edge may go on below it (same test as `closedBlocks`). */
internal fun isCutOff(unit: ReadingUnit, contentBottom: Int): Boolean {
    val lineHeight = (unit.bounds.bottom - unit.bounds.top) / unit.lineCount.coerceAtLeast(1)
    return unit.bounds.bottom + WRAPPED_GAP_FACTOR * lineHeight >= contentBottom
}

/**
 * Asks for the translations of a screen. Every line that is not in [index] and not already on its way
 * goes out in one streamed request, the active step first, then what follows, then what is above;
 * each line is stored and shown as soon as it arrives. A server without the streaming endpoint is
 * asked in small batches instead: the active units, then the next step's.
 *
 * A streamed request also asks what each word means. Those meanings follow the translations, and a
 * stream that only owes them neither counts against the limit nor leaves a line loading.
 *
 * At most [MAX_IN_FLIGHT] requests run at once. Answers are found again by the text's key, never by
 * position, so they survive scrolls, rebuilt units and a change of language.
 *
 * Not thread-safe: call every method, and run [scope], on one thread (the main dispatcher).
 */
internal class LineTranslator(
    private val scope: CoroutineScope,
    private val index: LineIndex,
    private val api: MonetApi,
    private val support: StreamSupport,
    private val clock: () -> Long,
    /** The units on screen at this moment; decides what is worth publishing and how a failure shows. */
    private val activeUnits: () -> List<ReadingUnit>,
    private val onChanged: () -> Unit,
    /** Gets the failure's type only: its message may quote the screen's text. */
    private val onError: (String) -> Unit = {},
) {
    private class Line(val key: LineKey, val text: String, val active: Boolean)

    private class Batch(
        val lines: List<Line>,
        val lang: LineLang,
        val surrounding: String?,
        val streamed: Boolean,
        /** [LineIndex.generation] of the screen it was planned for. */
        val generation: Int,
    ) {
        /** Request id to line, for the lines not answered yet. Ids mean nothing outside this request. */
        val pending = LinkedHashMap<String, Line>().apply { lines.forEachIndexed { i, line -> put("$i", line) } }

        /** Request id to translated line, for the word meanings not received yet. */
        val owed = LinkedHashMap<String, Owed>()
        var job: Job? = null
    }

    /** [value] is what was stored for the line, in case memory drops it before its meanings arrive. */
    private class Owed(val key: LineKey, val value: LineValue)

    private class Failure(val note: UiText?, val at: Long)

    private class Screen(val session: ReadingSession, val lang: LineLang, val contentBottom: Int, val generation: Int)

    private val queue = ArrayDeque<Batch>()
    private val inFlight = mutableListOf<Batch>()

    /** Streams with every translation in, still sending meanings. */
    private val glossing = mutableListOf<Batch>()

    /**
     * When a line that has its translation and no meanings may be asked for again for their sake:
     * never, after a stream that finished without them.
     */
    private val glossRetryAt = LinkedHashMap<LineKey, Long>()

    /** Kept in memory only; a line that is loading is one in [queue] or [inFlight]. */
    private val failed = LinkedHashMap<LineKey, Failure>()
    private var screen: Screen? = null
    private var turn = 0
    private var publishJob: Job? = null

    /** What the card shows for [text] right now. */
    fun chip(text: String, lang: LineLang): ChipText {
        val key = lang.key(text)
        // An old translation shows at once, and stays if asking again fails.
        index.peek(key)?.let {
            return ChipText.Text(it.translation, it.hint, it.details, awaitingGlosses = it.details?.glossed == false && awaitsGlosses(key))
        }
        if (isOnItsWay(key)) return ChipText.Loading
        failed[key]?.let { return ChipText.Unavailable(it.note) }
        // The index was cleared (sign out) under this screen: nothing is coming for this line.
        return if (screen?.let { isCleared(it.generation) } == true) ChipText.Unavailable(null) else ChipText.Loading
    }

    /** Looks [units] up on disk, so lines already known show at once. */
    suspend fun prepare(units: List<ReadingUnit>, lang: LineLang) {
        val keys = units.mapTo(HashSet()) { lang.key(it.text) }
        index.pin(keys)
        index.load(keys)
    }

    /**
     * Asks for what [session] needs now. Whatever was still waiting to be sent is replaced, so lines
     * the user has left are never sent. [contentBottom] is the bottom edge of the page on screen.
     */
    suspend fun request(session: ReadingSession, lang: LineLang, contentBottom: Int = Int.MAX_VALUE) {
        val mine = ++turn
        prepare(session.units, lang)
        // A newer call has taken over while the disk was being read.
        if (mine != turn) return
        screen = Screen(session, lang, contentBottom, index.generation)
        plan()
    }

    /** Forgets the failures among [units], so the next [request] asks again. Lines on their way stay. */
    fun forgetFailed(units: List<ReadingUnit>, lang: LineLang) {
        units.forEach { failed.remove(lang.key(it.text)) }
    }

    fun cancelAll() {
        turn++
        screen = null
        queue.clear()
        (inFlight + glossing).forEach(::cancel)
        publishJob?.cancel()
        index.pin(emptySet())
    }

    private fun plan() {
        val now = screen ?: return
        val (session, lang) = now.session to now.lang
        queue.clear()
        (inFlight + glossing).filter { isCleared(it.generation) }.forEach(::cancel)
        // A screen read before a sign-out is not asked for again.
        if (isCleared(now.generation)) return publishNow()
        val streamed = !support.isMissing(lang.server)
        val onScreen = session.units.mapTo(HashSet()) { lang.key(it.text) }
        fun isNeeded(batch: Batch) = batch.pending.values.any { it.key in onScreen }
        if (!streamed) inFlight.filterNot(::isNeeded).forEach(::cancel)

        var lines = wanted(now, streamed)
        // A third stream is needed: drop the older one nobody is waiting for, else the oldest. What
        // it still owed and is on screen goes into the new request, so no visible line is lost.
        if (streamed && lines.isNotEmpty() && inFlight.size >= MAX_IN_FLIGHT) {
            cancel(inFlight.firstOrNull { !isNeeded(it) } ?: inFlight.first())
            lines = wanted(now, streamed)
        }

        if (lines.isNotEmpty()) {
            val batches = if (streamed) {
                lines.chunked(MAX_STREAM_LINES)
            } else {
                val (active, ahead) = lines.partition { it.active }
                val first = active.take(FIRST_BATCH_LINES)
                listOf(first) + active.drop(FIRST_BATCH_LINES).chunked(MAX_BATCH_LINES) + listOf(ahead)
            }
            batches.filter { it.isNotEmpty() }.forEach {
                queue.add(Batch(it, lang, surrounding(session, lang, it, streamed), streamed, now.generation))
            }
            pump()
        }
        publishNow()
    }

    /**
     * The page text that helps translate [lines]. A stream carries the whole screen's lines, so only
     * what it leaves out is added; a small batch needs the rest of the page, its own lines included.
     */
    private fun surrounding(session: ReadingSession, lang: LineLang, lines: List<Line>, streamed: Boolean): String? {
        val sent = if (streamed) lines.mapTo(HashSet()) { it.key } else emptySet<LineKey>()
        return session.units.filter { sent.isEmpty() || lang.key(it.text) !in sent }
            .joinToString(" ") { it.text }
            .take(MAX_CONTEXT_CHARS)
            .ifEmpty { null }
    }

    /** The lines to ask for, in order, each key once. */
    private fun wanted(now: Screen, streamed: Boolean): List<Line> {
        val session = now.session
        val below = if (streamed) session.units.drop(session.end) else session.upcoming().take(MAX_PREFETCH_LINES)
        val above = if (streamed) session.read else emptyList()
        val rest = (below + above).filterNot { isCutOff(it, now.contentBottom) }
        val seen = HashSet<LineKey>()
        return (session.active.map { it to true } + rest.map { it to false }).mapNotNull { (unit, active) ->
            val key = now.lang.key(unit.text)
            if (unit.text.isBlank() || !seen.add(key) || !needsRequest(key, streamed)) null else Line(key, unit.text, active)
        }
    }

    private fun needsRequest(key: LineKey, streamed: Boolean): Boolean {
        if (isOnItsWay(key)) return false
        val value = index.peek(key)
        if (value != null && index.isFresh(value)) {
            // Stored without its meanings (the stream broke or was dropped): worth asking for them.
            return streamed && value.details?.glossed == false && clock() >= (glossRetryAt[key] ?: 0L)
        }
        val failure = failed[key] ?: return true
        return clock() - failure.at >= RETRY_AFTER_MS
    }

    private fun isOnItsWay(key: LineKey): Boolean =
        inFlight.any { batch -> batch.pending.values.any { it.key == key } || batch.owed.values.any { it.key == key } } ||
            glossing.any { batch -> batch.owed.values.any { it.key == key } } ||
            queue.any { batch -> batch.lines.any { it.key == key } }

    private fun awaitsGlosses(key: LineKey): Boolean =
        (inFlight + glossing + queue).any { batch ->
            batch.streamed && (batch.pending.values.any { it.key == key } || batch.owed.values.any { it.key == key })
        }

    private fun cancel(batch: Batch) {
        // Removed here, not when the coroutine resumes: its lines may be asked for again right away.
        inFlight.remove(batch)
        glossing.remove(batch)
        // Dropped by us, not by the server: the meanings it owed may be asked for at once.
        batch.pending.values.forEach { glossRetryAt.remove(it.key) }
        batch.owed.values.forEach { glossRetryAt.remove(it.key) }
        batch.job?.cancel()
    }

    private fun pump() {
        while (inFlight.size < MAX_IN_FLIGHT) {
            val batch = queue.removeFirstOrNull() ?: return
            if (isCleared(batch.generation)) continue
            inFlight.add(batch)
            if (batch.streamed) batch.pending.values.forEach { retryGlossesAt(it.key, clock() + RETRY_AFTER_MS) }
            // Lazy, so the job is known before anything runs, even on an immediate dispatcher.
            val job = scope.launch(start = CoroutineStart.LAZY) { send(batch) }
            batch.job = job
            job.start()
        }
    }

    private suspend fun send(batch: Batch) {
        val request = AnnotateLinesRequest(
            lines = batch.pending.map { (id, line) -> LineInput(id, line.text.take(MAX_LINE_CHARS)) },
            targetLang = batch.lang.target,
            sourceLang = batch.lang.source,
            context = AnnotationContext(surrounding = batch.surrounding, app = SCREEN_OCR_HINT),
            glosses = if (batch.streamed) true else null,
        )
        try {
            if (batch.streamed) {
                api.annotateLinesStream(request).collect { event ->
                    when (event) {
                        is LineEvent.Line -> answer(batch, event.line)
                        is LineEvent.Glosses -> meanings(batch, event)
                    }
                }
            } else {
                api.annotateLines(request).lines.forEach { answer(batch, it) }
            }
            // Anything the server skipped must not stay "loading" forever.
            finish(batch, null, done = true)
        } catch (e: CancellationException) {
            inFlight.remove(batch)
            glossing.remove(batch)
            throw e
        } catch (e: ApiException) {
            if (batch.streamed && (e.status == 404 || e.status == 405)) {
                fallBack(batch)
            } else {
                finish(batch, if (e.isOffline) uiText(R.string.common_unreachable) else e.problem?.title?.let { UiText.Raw(it) })
            }
        } catch (e: Exception) {
            onError(e.javaClass.name)
            finish(batch, null)
        }
    }

    /** Signed out since it was sent: the answers are nobody's, so stop asking. */
    private fun dropIfCleared(batch: Batch): Boolean {
        if (!isCleared(batch.generation)) return false
        cancel(batch)
        pump()
        publishSoon(batch.lines.map { it.key })
        return true
    }

    private fun answer(batch: Batch, answer: LineAnnotation) {
        if (batch !in inFlight || dropIfCleared(batch)) return
        val line = batch.pending.remove(answer.id) ?: return
        if (answer.translation.isBlank()) {
            fail(line, null)
        } else {
            failed.remove(line.key)
            val hint = answer.expressions.firstOrNull()?.kind?.underlineStyle()
            val details = PackedDetails.of(answer)?.keepingGlosses(index.peek(line.key)?.details)
            val value = LineValue(answer.translation, hint, clock(), details)
            // Stored under the pair it was asked for, on screen or not.
            index.put(line.key, value, batch.generation)
            if (batch.streamed && details != null) batch.owed[answer.id] = Owed(line.key, value)
        }
        publishSoon(listOf(line.key))
        // Only meanings left: the next request need not wait for them.
        if (batch.pending.isEmpty() && batch.owed.isNotEmpty()) setAside(batch)
    }

    private fun setAside(batch: Batch) {
        inFlight.remove(batch)
        glossing.add(batch)
        if (glossing.size > MAX_GLOSSING) {
            val onScreen = activeKeys()
            val older = glossing.dropLast(1)
            cancel(older.firstOrNull { b -> b.owed.values.none { it.key in onScreen } } ?: older.first())
        }
        pump()
    }

    private fun meanings(batch: Batch, event: LineEvent.Glosses) {
        if (batch !in inFlight && batch !in glossing) return
        if (dropIfCleared(batch)) return
        val owed = batch.owed.remove(event.id) ?: return
        // A later answer may have replaced what this stream stored; its own words must match then.
        val current = index.peek(owed.key) ?: owed.value
        val details = current.details?.withGlosses(event.glosses, event.expressions) ?: return
        index.put(owed.key, current.copy(details = details), batch.generation)
        glossRetryAt.remove(owed.key)
        publishSoon(listOf(owed.key))
    }

    private fun retryGlossesAt(key: LineKey, at: Long) {
        glossRetryAt.remove(key)
        glossRetryAt[key] = at
        while (glossRetryAt.size > MAX_GLOSS_RETRIES) glossRetryAt.remove(glossRetryAt.keys.first())
    }

    /**
     * The request is over; what is still pending failed. Meanings still owed are simply not coming:
     * with [done] the server has none, otherwise they may be asked for again later.
     */
    private fun finish(batch: Batch, note: UiText?, done: Boolean = false) {
        if (!inFlight.remove(batch) && !glossing.remove(batch)) return
        val missing = batch.pending.values.toList()
        missing.forEach { fail(it, note) }
        val without = batch.owed.values.map { it.key }
        if (done) without.forEach { retryGlossesAt(it, Long.MAX_VALUE) }
        batch.pending.clear()
        batch.owed.clear()
        pump()
        publishSoon(missing.map { it.key } + without)
    }

    private fun fallBack(batch: Batch) {
        if (!inFlight.remove(batch)) return
        support.markMissing(batch.lang.server)
        plan()
    }

    /**
     * A line that is (or was, when sent) on screen says it is unavailable. One nobody has seen is
     * simply forgotten, so reaching it asks again.
     */
    private fun fail(line: Line, note: UiText?) {
        failed.remove(line.key)
        if (!line.active && line.key !in activeKeys()) return
        failed[line.key] = Failure(note, clock())
        while (failed.size > MAX_FAILURES) failed.remove(failed.keys.first())
    }

    private fun isCleared(generation: Int) = generation != index.generation

    private fun activeKeys(): Set<LineKey> {
        val lang = screen?.lang ?: return emptySet()
        return activeUnits().mapTo(HashSet()) { lang.key(it.text) }
    }

    private fun publishNow() {
        publishJob?.cancel()
        onChanged()
    }

    /** Answers that arrive close together are shown together; ones nobody sees are not published. */
    private fun publishSoon(keys: List<LineKey>) {
        if (publishJob?.isActive == true) return
        val visible = activeKeys()
        if (keys.none { it in visible }) return
        publishJob = scope.launch {
            delay(PUBLISH_DELAY_MS)
            publishJob = null
            onChanged()
        }
    }

    companion object {
        const val MAX_IN_FLIGHT = 2
        const val MAX_GLOSSING = 2
        const val MAX_GLOSS_RETRIES = 2_000
        const val MAX_STREAM_LINES = 50
        const val FIRST_BATCH_LINES = 4
        const val MAX_BATCH_LINES = 6
        const val MAX_PREFETCH_LINES = 6
        const val MAX_LINE_CHARS = 500
        const val MAX_CONTEXT_CHARS = 1_800
        const val MAX_FAILURES = 600
        const val RETRY_AFTER_MS = 30_000L
        const val PUBLISH_DELAY_MS = 40L

        /** Tells the API the text was read off the screen, so it can allow for OCR slips. */
        const val SCREEN_OCR_HINT = "screen-ocr"
    }
}
