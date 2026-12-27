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
     * @param recognize OCR on one strip, returning lines in frame coordinates.
     * @param onFirstStrip on a full read, gets the lines above the cut row before the rest is
     *   recognized. Cancelling the caller there, or during OCR, skips what is left.
     */
    suspend fun read(
        profile: FrameProfile,
        area: Strip,
        mask: List<SelRect>,
        recognize: suspend (Strip) -> List<ScreenLine>,
        onFirstStrip: suspend (lines: List<ScreenLine>, cut: Int) -> Unit,
    ): ScreenRead {
        val (before, since) = snapshot()
        val plan = planReuse(profile, before, area, mask)

        suspend fun recognizeIn(strip: Strip): List<ScreenLine> {
            currentCoroutineContext().ensureActive()
            // The crop may be taller than the strip; whatever is centred outside it is not its business.
            return recognize(strip).filter { it in strip }
        }

        fun finish(kept: List<KeptLine>, dy: Int?, reused: Int, rows: Int): ScreenRead {
            val sorted = kept.sortedWith(compareBy({ it.top }, { it.left }))
            keep(ReadMemory(profile, sorted, area, mask), since)
            return ScreenRead(sorted.map { it.toLine() }, dy, reused, rows)
        }

        if (plan is ReusePlan.Partial) {
            val fresh = plan.strips.flatMap { recognizeIn(it) }
            return finish(plan.reused + fresh.map(KeptLine::of), plan.dy, plan.reused.size, plan.strips.sumOf { it.height })
        }

        val cut = firstStripCut(profile, mask, area)
            ?: return finish(recognizeIn(area).map(KeptLine::of), null, 0, area.height)
        val first = Strip(area.top, cut)
        val top = recognizeIn(first)
        keep(ReadMemory(profile, top.map(KeptLine::of), first, mask), since)
        onFirstStrip(top, cut)
        val rest = recognizeIn(Strip(cut, area.bottom))
        return finish((top + rest).map(KeptLine::of), null, 0, area.height)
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
        (it.left / size.scaleX).toInt() - 2,
        (it.top / size.scaleY).toInt() - 2,
        kotlin.math.ceil(it.right / size.scaleX).toInt() + 2,
        kotlin.math.ceil(it.bottom / size.scaleY).toInt() + 2,
    )
}
