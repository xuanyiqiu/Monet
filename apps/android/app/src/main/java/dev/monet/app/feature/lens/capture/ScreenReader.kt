package dev.monet.app.feature.lens.capture

import dev.monet.app.core.network.Lang
import dev.monet.app.core.network.SourceLang

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** A gap this tall (capture pixels) almost certainly separates paragraphs: the best place to cut. */
private const val LARGE_GAP = 24
private const val MIN_GAP = 2
/** The bubble casts a shadow a little beyond its window. */
private const val CONTROL_MARGIN = 8
private const val EARLIEST_CUT = 0.2f
private const val AIMED_CUT = 1f / 3
private const val LATEST_CUT = 0.55f

/**
 * The row where a full read may be split: the middle of a blank run about a third down [area],
 * preferring a large gap. Null when there is no blank run to cut at, or nothing left below it.
 */
fun firstStripCut(profile: FrameProfile, mask: List<SelRect>, area: Strip): Int? {
    val own = Mask(mask, profile.bins)
    val bands = inkBands(profile, own, area)
    val from = area.top + (area.height * EARLIEST_CUT).toInt()
    val to = area.top + (area.height * LATEST_CUT).toInt()
    val aim = area.top + (area.height * AIMED_CUT).toInt()
    // Only gaps with ink on both sides: a cut anywhere else splits nothing off.
    val gaps = bands.zipWithNext { a, b -> Strip(a.bottom, b.top) }
        .filter { it.height >= MIN_GAP && (it.top + it.bottom) / 2 in from..to }
    val large = gaps.filter { it.height >= LARGE_GAP }.minByOrNull { abs((it.top + it.bottom) / 2 - aim) }
    val gap = large ?: gaps.maxByOrNull { it.height } ?: return null
    return (gap.top + gap.bottom) / 2
}

/** The result of one read, in capture pixels. */
data class ScreenRead(
    val lines: List<ScreenLine>,
    /** Rows moved since the last read; null when this was a full read. */
    val dy: Int?,
    val reused: Int,
    /** Rows handed to OCR. */
    val rows: Int,
)

/** Blank rows put between strips that share one OCR call. */
internal const val SEAM = 24

/** How far an OCR box may reach past its strip into a seam. */
private const val SEAM_SLACK = 8

/** A strip and the row it starts at in the stacked picture. */
data class Placed(val strip: Strip, val at: Int)

/** Stacks [strips] into one picture, [SEAM] rows apart, so that they cost one OCR call. */
fun stack(strips: List<Strip>): List<Placed> {
    var at = 0
    return strips.map { Placed(it, at).also { placed -> at = placed.at + it.height + SEAM } }
}

/** Lines found on the stacked picture, back in frame rows. One that straddles a seam is dropped. */
fun unstack(lines: List<ScreenLine>, placed: List<Placed>): List<ScreenLine> = lines.mapNotNull { line ->
    val home = placed.firstOrNull { line.top >= it.at - SEAM_SLACK && line.bottom <= it.at + it.strip.height + SEAM_SLACK }
        ?: return@mapNotNull null
    val move = home.strip.top - home.at
    line.copy(top = line.top + move, bottom = line.bottom + move)
}

/**
 * Reads frames into lines, doing as little OCR as is safe: after a scroll only what is new on screen
 * is recognized, and a full read delivers the top of the screen before the rest.
 */
class ScreenReader {
    private var memory: ReadMemory? = null
    private var generation = 0

    /** Drops what was kept: the next read is a full one. */
    @Synchronized
    fun forget() {
        memory = null
        generation++
    }

    @Synchronized
    private fun snapshot(): Pair<ReadMemory?, Int> = memory to generation

    /** A read that was overtaken by [forget] must not bring its frame back. */
    @Synchronized
    private fun keep(next: ReadMemory, since: Int) {
        if (since == generation) memory = next
    }

    /**
     * @param area the content rows of the frame; nothing outside them is recognized.
     * @param mask areas covered by the Lens's own controls, in capture pixels.
     * @param recognize OCR on some strips in one call, returning lines in frame coordinates. It should
     *   return what it found even when the caller was cancelled meanwhile: that is kept for later.
     * @param early asked with the lines known so far and the row down to which nothing is missing,
     *   before the rest is recognized. With [probe] set it only says whether it would show them.
     *   Returns whether they were (or would be) shown.
     * @param onPlan told what is going to be done, before any OCR.
     */
    suspend fun read(
        profile: FrameProfile,
        area: Strip,
        mask: List<SelRect>,
        recognize: suspend (List<Strip>) -> List<ScreenLine>,
        early: suspend (lines: List<ScreenLine>, known: Int, probe: Boolean) -> Boolean,
        onPlan: (ReusePlan, millis: Long) -> Unit = { _, _ -> },
    ): ScreenRead {
        val (before, since) = snapshot()
        val started = System.nanoTime()
        val plan = planReuse(profile, before, area, mask)
        onPlan(plan, (System.nanoTime() - started) / 1_000_000)

        val partial = plan as? ReusePlan.Partial
        val cut = if (partial == null) firstStripCut(profile, mask, area) else null
        val pending = when {
            partial != null -> partial.strips
            cut != null -> listOf(Strip(area.top, cut), Strip(cut, area.bottom))
            else -> listOf(area)
        }.toMutableList()
        val rows = pending.sumOf { it.height }
        val known = partial?.reused.orEmpty().toMutableList()

        fun lines() = known.sortedWith(compareBy({ it.top }, { it.left })).map { it.toLine() }

        suspend fun recognizeNow(strips: List<Strip>) {
            currentCoroutineContext().ensureActive()
            // A crop may be taller than its strip; whatever is centred outside is not its business.
            val found = recognize(strips).filter { line -> strips.any { line in it } }
            known += found.map(KeptLine::of)
            pending.removeAll(strips)
            keep(ReadMemory(profile, known.toList(), complement(area, pending), mask), since)
            currentCoroutineContext().ensureActive()
        }

        if (partial == null) {
            if (cut != null) {
                recognizeNow(listOf(pending.first()))
                early(lines(), cut, false)
            }
        } else if (pending.isNotEmpty()) {
            // What is unchanged may be enough to show already. If only a strip above is in the way,
            // read that one alone first.
            val shown = early(lines(), pending.first().top, false)
            if (!shown && pending.size > 1 && early(lines(), pending[1].top, true)) {
                recognizeNow(listOf(pending.first()))
                early(lines(), pending.first().top, false)
            }
        }
        if (pending.isNotEmpty()) recognizeNow(pending.toList())

        val all = lines()
        // Also after a read with nothing to recognize: the next one compares with this frame.
        keep(ReadMemory(profile, known.toList(), listOf(area), mask), since)
        return ScreenRead(all, partial?.dy, partial?.reused?.size ?: 0, rows)
    }
}

/**
 * The blocks of a first strip that can safely be shown: in reading order, up to the first one that a
 * line below row [cutY] could still belong to. Showing only this prefix keeps a paragraph whole and
 * the shown units in place when the rest arrives.
 */
fun closedBlocks(blocks: List<TextBlock>, cutY: Int): List<TextBlock> =
    blocks.takeWhile { b -> b.bottom + WRAPPED_GAP_FACTOR * b.lines.last().height < cutY }

/**
 * Where the band starts when only the units of the first strip are known, or null to wait for the
 * rest of the screen: there must be enough unread units to fill the step (so the card does not
 * change when more arrive), and the first must not look like interface. That is asked whatever
 * script the page seems to be in, because a strip holding only a toolbar and a popup says little
 * about the page. [knownTexts] is all the text read so far, shown or not.
 */
fun firstStripStart(
    units: List<ReadingUnit>,
    knownTexts: List<String>,
    history: ReadHistory,
    linesPerStep: Int,
    target: Lang,
    source: SourceLang,
): Int? {
    val skip = interfaceUnitIds(units, target, source, page = dominantScript(knownTexts, source))
    val index = reanchorIndex(units, history, skip)
    if (units.size - index < linesPerStep) return null
    val otherScript = if (target == Lang.ZH) Script.LATIN else Script.HAN
    return index.takeUnless { isInterfaceText(units[index].text, otherScript, target) }
}

/** [shown] unchanged, followed by the units of [all] that are not among them, with ids carrying on. */
fun appendUnits(shown: List<ReadingUnit>, all: List<ReadingUnit>): List<ReadingUnit> {
    val have = shown.mapTo(HashSet()) { it.text to it.bounds }
    val added = all.filter { (it.text to it.bounds) !in have }
    return shown + added.mapIndexed { i, unit -> unit.copy(id = "u${shown.size + i}") }
}

/** The content rows of a capture, between the status bar and the navigation bar (both in screen pixels). */
fun contentStrip(size: CaptureSize, contentTop: Int, contentBottom: Int): Strip {
    val top = (contentTop / size.scaleY).toInt().coerceIn(0, size.height - 1)
    val bottom = kotlin.math.ceil(contentBottom / size.scaleY).toInt()
    return Strip(top, max(top + 1, min(bottom, size.height)))
}

/** Screen rectangles of the Lens's controls in capture pixels, grown a little for resampling. */
fun toCapture(size: CaptureSize, regions: List<SelRect>): List<SelRect> = regions.map {
    SelRect(
        (it.left / size.scaleX).toInt() - CONTROL_MARGIN,
        (it.top / size.scaleY).toInt() - CONTROL_MARGIN,
        kotlin.math.ceil(it.right / size.scaleX).toInt() + CONTROL_MARGIN,
        kotlin.math.ceil(it.bottom / size.scaleY).toInt() + CONTROL_MARGIN,
    )
}
