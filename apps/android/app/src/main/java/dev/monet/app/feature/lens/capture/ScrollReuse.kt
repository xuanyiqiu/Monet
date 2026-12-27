package dev.monet.app.feature.lens.capture

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.roundToInt

/** A horizontal slice of a frame, rows [top] until [bottom], to run OCR on. */
data class Strip(val top: Int, val bottom: Int) {
    val height: Int get() = bottom - top

    operator fun contains(line: ScreenLine): Boolean = line.centerY in top until bottom
}

/** A recognized line kept for the next read, in capture pixels; rows stay fractional so shifts do not drift. */
data class KeptLine(val text: String, val left: Int, val top: Float, val right: Int, val bottom: Float) {
    fun toLine(): ScreenLine = ScreenLine(text, left, top.roundToInt(), right, bottom.roundToInt())

    companion object {
        fun of(line: ScreenLine) = KeptLine(line.text, line.left, line.top.toFloat(), line.right, line.bottom.toFloat())
    }
}

/**
 * What the last read saw: its frame, the lines known on it (before any filtering), the rows they are
 * complete for ([covered]: recognized, verified or blank) and the areas the Lens's own controls hid
 * ([mask], capture pixels).
 */
class ReadMemory(
    val profile: FrameProfile,
    val lines: List<KeptLine>,
    val covered: List<Strip>,
    val mask: List<SelRect>,
)

/** The rows of [area] that are in none of [holes] (sorted, not overlapping). */
internal fun complement(area: Strip, holes: List<Strip>): List<Strip> {
    val out = mutableListOf<Strip>()
    var from = area.top
    for (hole in holes) {
        if (hole.top > from) out += Strip(from, hole.top)
        from = maxOf(from, hole.bottom)
    }
    if (area.bottom > from) out += Strip(from, area.bottom)
    return out
}

/** How to read a new frame using the last one. */
sealed interface ReusePlan {
    /** Nothing safe to reuse. */
    data class Full(val reason: String) : ReusePlan

    /** [reused] lines are on screen unchanged (moved by [dy] rows, or static); only [strips] need OCR. */
    data class Partial(val dy: Int, val reused: List<KeptLine>, val strips: List<Strip>) : ReusePlan
}

/** Which bins of which rows the Lens's own controls cover. */
internal class Mask(private val regions: List<SelRect>, private val bins: Int) {
    // An indexed loop: this runs millions of times while searching for the shift.
    fun covers(row: Int, bin: Int): Boolean {
        for (i in regions.indices) {
            val r = regions[i]
            if (row >= r.top && row < r.bottom && bin * BIN_WIDTH < r.right && (bin + 1) * BIN_WIDTH > r.left && bin < bins) return true
        }
        return false
    }
}

/** A row with no text in it: every bin outside the controls is flat. */
internal fun isBlankRow(profile: FrameProfile, mask: Mask, row: Int): Boolean {
    for (bin in 0 until profile.bins) {
        if (!profile.isFlat(row, bin) && !mask.covers(row, bin)) return false
    }
    return true
}

/** Runs of rows that are not blank, within [area]. Each holds one or more whole lines of text, or an image. */
internal fun inkBands(profile: FrameProfile, mask: Mask, area: Strip): List<Strip> {
    val bands = mutableListOf<Strip>()
    var start = -1
    for (row in area.top until area.bottom) {
        if (!isBlankRow(profile, mask, row)) {
            if (start < 0) start = row
        } else if (start >= 0) {
            bands += Strip(start, row)
            start = -1
        }
    }
    if (start >= 0) bands += Strip(start, area.bottom)
    return bands
}

// ---- Shift estimation ------------------------------------------------------------------------

/** Only every third bin is looked at while searching: enough to line rows up, and three times cheaper. */
private const val SEARCH_BIN_STEP = 3
private const val SEARCH_ROW_STEP = 2
private const val MIN_SEARCH_INLIERS = 16
private const val MIN_INLIER_FRACTION = 0.4f
private const val MAX_SHIFT_FRACTION = 0.85f
private const val COARSE_STEP = 4
private const val COARSE_KEPT = 16

/** Two rows count as the same while searching below this share of their contrast (looser than verifying). */
private const val SEARCH_SHARE = 0.2f
private const val SEARCH_FLOOR = 4f
private const val SEARCH_CEILING = 24f

/** How far apart two rows are, as a multiple of what still counts as the same row (1). */
private fun rowDistance(now: FrameProfile, before: FrameProfile, mask: Mask, row: Int, oldRow: Int, binStep: Int): Float {
    var sum = 0f
    var count = 0
    var contrast = 0
    var bin = 0
    while (bin < now.bins) {
        if (!mask.covers(row, bin) && !mask.covers(oldRow, bin)) {
            sum += abs(now.mean(row, bin) - before.mean(oldRow, bin))
            contrast = max(contrast, max(now.range(row, bin), before.range(oldRow, bin)))
            count++
        }
        bin += binStep
    }
    if (count == 0) return 0f
    return sum / count / (contrast * SEARCH_SHARE).coerceIn(SEARCH_FLOOR, SEARCH_CEILING)
}

/**
 * How many rows the page moved between [before] and [now] (negative: it scrolled down, content went
 * up). Static rows at the top and bottom (toolbars) are left out of the vote. Null when no shift
 * explains enough of the screen. This only proposes: every line is verified against it afterwards.
 */
internal fun estimateShift(now: FrameProfile, before: FrameProfile, mask: Mask, area: Strip): Int? {
    var top = area.top
    while (top < area.bottom && rowDistance(now, before, mask, top, top, 1) <= 1f) top++
    if (top == area.bottom) return 0
    var bottom = area.bottom
    while (bottom > top && rowDistance(now, before, mask, bottom - 1, bottom - 1, 1) <= 1f) bottom--

    val rows = (top until bottom step SEARCH_ROW_STEP).filter { !isBlankRow(now, mask, it) }
    // What changed holds no text at all: there is nothing to line up.
    if (rows.isEmpty()) return 0
    val reach = ((bottom - top) * MAX_SHIFT_FRACTION).toInt()

    fun score(dy: Int, sample: List<Int>, minInliers: Int): Float {
        var inliers = 0
        var compared = 0
        var score = 0f
        for (row in sample) {
            val old = row - dy
            if (old < top || old >= bottom) continue
            compared++
            val distance = rowDistance(now, before, mask, row, old, SEARCH_BIN_STEP)
            if (distance <= 1f) {
                inliers++
                // Closer rows count for more, so the true shift beats one that is merely similar.
                score += 2f - distance
            }
        }
        return if (inliers < minInliers || inliers < compared * MIN_INLIER_FRACTION) 0f else score
    }

    // A first pass on a few rows, then all of them for the shifts that looked best.
    val few = rows.filterIndexed { i, _ -> i % COARSE_STEP == 0 }
    val candidates = (-reach..reach).map { it to score(it, few, MIN_SEARCH_INLIERS / COARSE_STEP) }
        .filter { it.second > 0f }
        .sortedByDescending { it.second }
        .take(COARSE_KEPT)
    return candidates.map { it.first to score(it.first, rows, MIN_SEARCH_INLIERS) }
        .filter { it.second > 0f }
        .maxByOrNull { it.second }
        ?.first
}

// ---- Verification ----------------------------------------------------------------------------

/*
 * The frame is mirrored smaller than the screen, so after a scroll the same glyph is sampled a
 * fraction of a pixel off. A pixel therefore counts as different only when it lies outside what the
 * old frame shows in the rows around its place, by more than a share of the contrast there; and the
 * same the other way round, so ink that disappeared is seen too. What is left is averaged over
 * blocks about the size of a punctuation mark. On real captures of a Chrome page the worst block of
 * an unchanged band reached 0.077, and the smallest change tried (a full stop swapped for a comma)
 * 0.155. The limit sits between them, nearer to the unchanged ones.
 */
internal const val DIFFERENCE_LIMIT = 0.11f

/** Share of the local contrast a pixel may be outside the old values before it counts at all. */
private const val NOISE_SHARE = 0.25f
private const val NOISE_MIN_CONTRAST = 20
private const val SCALE_MIN_CONTRAST = 48
private const val BLOCK_ROWS = 6

/** Blocks are two cells wide and overlap by one. */
private const val CELL_WIDTH = 4

/** Sub-pixel shifts around the estimate: screen scrolls land on thirds of a capture pixel. */
private val FINE_STEPS = (-4..4).map { it / 3f }

/** How many of those shifts, the most promising first, are checked pixel by pixel. */
private const val SHIFTS_VERIFIED = 9

/**
 * The worst block of [rows] of [from], compared with the rows [shift] above them in [to], as a
 * multiple of [DIFFERENCE_LIMIT]. Infinite when there is something where [to] was hidden by the
 * controls. Stops once over [stopAt].
 */
private fun worstBlock(
    from: FrameProfile,
    to: FrameProfile,
    fromMask: Mask,
    toMask: Mask,
    rows: IntRange,
    shift: Float,
    stopAt: Float,
): Float {
    val width = from.usableWidth
    val cells = (width + CELL_WIDTH - 1) / CELL_WIDTH
    val window = minOf(BLOCK_ROWS, rows.count())
    if (window <= 0) return 0f
    val recent = FloatArray(window * cells)
    val sums = FloatArray(cells)
    val row = FloatArray(cells)
    val allowed = DIFFERENCE_LIMIT * window * 2 * CELL_WIDTH
    var worst = 0f
    var n = 0
    for (y in rows) {
        row.fill(0f)
        val place = y - shift
        val near = place.roundToInt().coerceIn(0, to.height - 1)
        val low = (floor(place + 0.001f).toInt() - 1).coerceIn(0, to.height - 1)
        val high = (ceil(place - 0.001f).toInt() + 1).coerceIn(0, to.height - 1)
        for (bin in 0 until from.bins) {
            if (fromMask.covers(y, bin)) continue
            val start = bin * BIN_WIDTH
            val end = minOf(start + BIN_WIDTH, width)
            if (toMask.covers(near, bin)) {
                // Hidden there: only known to be the same when there is nothing here.
                if (!from.isFlat(y, bin)) return Float.POSITIVE_INFINITY
                continue
            }
            val contrast = max(from.range(y, bin), to.range(near, bin))
            val noise = (NOISE_SHARE * max(contrast, NOISE_MIN_CONTRAST)).toInt()
            val scale = max(contrast, SCALE_MIN_CONTRAST).toFloat()
            for (x in start until end) {
                val v = from.luma(y, x)
                if (abs(v - to.luma(near, x)) <= noise) continue
                var lowest = 255
                var highest = 0
                for (r in low..high) {
                    val o = to.luma(r, x)
                    if (o < lowest) lowest = o
                    if (o > highest) highest = o
                }
                val outside = max(v - highest, lowest - v) - noise
                if (outside > 0) row[x / CELL_WIDTH] += outside / scale
            }
        }
        val slot = (n % window) * cells
        for (c in 0 until cells) {
            sums[c] += row[c] - recent[slot + c]
            recent[slot + c] = row[c]
        }
        n++
        if (n >= window) {
            for (c in 0 until cells - 1) {
                val ratio = (sums[c] + sums[c + 1]) / allowed
                if (ratio > worst) worst = ratio
            }
            if (worst > stopAt) return worst
        }
    }
    return worst
}

/**
 * How different [rows] of [now] are from the rows [shift] above them in [before], both ways: up to 1
 * is unchanged. Infinite when that cannot be checked (rows the last read does not cover, or text
 * where the controls hid the old frame).
 */
internal fun difference(
    now: FrameProfile,
    before: ReadMemory,
    oldMask: Mask,
    newMask: Mask,
    rows: IntRange,
    shift: Float,
    stopAt: Float = 1f,
): Float {
    val first = rows.first - shift
    val last = rows.last - shift
    if (before.covered.none { first >= it.top && last <= it.bottom - 1 }) return Float.POSITIVE_INFINITY
    val forward = worstBlock(now, before.profile, newMask, oldMask, rows, shift, stopAt)
    if (forward > stopAt) return forward
    val old = ceil(first - 0.001f).toInt()..floor(last + 0.001f).toInt()
    return max(forward, worstBlock(before.profile, now, oldMask, newMask, old, -shift, stopAt))
}

/** A cheap ranking of shifts for [rows], from the row means only. */
private fun roughDifference(now: FrameProfile, before: FrameProfile, mask: Mask, rows: IntRange, shift: Float): Float {
    var sum = 0f
    for (row in rows step 2) {
        for (bin in 0 until now.bins) {
            if (!mask.covers(row, bin)) sum += abs(now.mean(row, bin) - before.meanAt(row - shift, bin))
        }
    }
    return sum
}

// ---- Planning --------------------------------------------------------------------------------

/** OCR boxes may reach a little into the blank rows around their glyphs. */
private const val BOX_SLACK = 4

/** Blank rows taken along with a strip, as a margin for OCR. */
private const val STRIP_PADDING = 12

/** With less of the content than this unchanged, a full read shows the card sooner. */
private const val MIN_REUSED_FRACTION = 0.15f

/** What became of one band of the new frame: the [lines] it gives, or [why] it must be read again. */
internal class Band(val rows: Strip, val lines: List<KeptLine>?, val why: String = "", val difference: Float = 0f)

private fun KeptLine.under(regions: List<SelRect>): Boolean =
    regions.any { left < it.right && right > it.left && top < it.bottom && bottom > it.top }

/**
 * The lines of [band] as they were last time, moved into place, unless the band has to be
 * recognized again: it touches the edge of [area] (it may be cut off), its rows or the blank rows
 * around it do not match the old frame, or one of its old lines is not wholly inside it.
 */
private fun reuse(
    band: Strip,
    now: FrameProfile,
    before: ReadMemory,
    mask: List<SelRect>,
    area: Strip,
    dy: Int,
): Band {
    if (band.top <= area.top || band.bottom >= area.bottom) return Band(band, null, "edge")
    val oldMask = Mask(before.mask, now.bins)
    val newMask = Mask(mask, now.bins)
    // One blank row either side must match too, so the old content did not go on further.
    val rows = band.top - 1..band.bottom
    val both = Mask(mask + before.mask, now.bins)
    val shifts = FINE_STEPS.map { dy + it }.sortedBy { roughDifference(now, before.profile, both, rows, it) }.take(SHIFTS_VERIFIED)
    var shift = 0f
    var best = Float.POSITIVE_INFINITY
    // Static content (a toolbar) stays at 0.
    for (candidate in listOf(0f) + shifts) {
        val d = difference(now, before, oldMask, newMask, rows, candidate)
        if (d < best) {
            best = d
            shift = candidate
        }
        if (best <= 1f) break
    }
    if (best > 1f) return Band(band, null, if (best.isInfinite()) "not covered or hidden before" else "differs", best * DIFFERENCE_LIMIT)

    val lines = mutableListOf<KeptLine>()
    for (old in before.lines) {
        val moved = old.copy(top = old.top + shift, bottom = old.bottom + shift)
        if (moved.bottom <= band.top + BOX_SLACK || moved.top >= band.bottom - BOX_SLACK) continue
        val inside = moved.top >= band.top - BOX_SLACK && moved.bottom <= band.bottom + BOX_SLACK
        if (!inside) return Band(band, null, "old line reaches outside")
        if (old.under(before.mask)) return Band(band, null, "under the controls before")
        if (moved.under(mask)) return Band(band, null, "under the controls now")
        // The band is inside the area, so what a box has above or below it is blank. Left there, a
        // box could end up over the status bar, and the whole block it belongs to be dropped.
        lines += moved.copy(top = maxOf(moved.top, area.top + 1f), bottom = minOf(moved.bottom, area.bottom - 1f))
    }
    return Band(band, lines, difference = best * DIFFERENCE_LIMIT)
}

/** Consecutive bands to read become one strip, padded into the blank rows around it. */
private fun stripsOf(bands: List<Band>, area: Strip): List<Strip> {
    val strips = mutableListOf<Strip>()
    var i = 0
    while (i < bands.size) {
        if (bands[i].lines != null) {
            i++
            continue
        }
        var j = i
        while (j + 1 < bands.size && bands[j + 1].lines == null) j++
        val above = if (i > 0) bands[i - 1].rows.bottom else area.top
        val below = if (j + 1 < bands.size) bands[j + 1].rows.top else area.bottom
        strips += Strip(
            maxOf(above, bands[i].rows.top - STRIP_PADDING),
            minOf(below, bands[j].rows.bottom + STRIP_PADDING),
        )
        i = j + 1
    }
    return strips
}

/** Every band of [now] with what became of it. */
internal fun checkBands(now: FrameProfile, before: ReadMemory, area: Strip, mask: List<SelRect>, dy: Int): List<Band> =
    inkBands(now, Mask(mask, now.bins), area).map { reuse(it, now, before, mask, area, dy) }

/**
 * Decides what of the new frame [now] still has to be recognized. A line is reused only when the
 * pixels of its whole rows, across the full width, are the ones it was read from, so a wrong shift
 * estimate costs speed, never a wrong text. [area] is the content rows of the frame.
 */
fun planReuse(now: FrameProfile, before: ReadMemory?, area: Strip, mask: List<SelRect>): ReusePlan {
    if (before == null) return ReusePlan.Full("first")
    if (before.profile.width != now.width || before.profile.height != now.height) return ReusePlan.Full("size")
    val bothMasks = Mask(mask + before.mask, now.bins)
    val dy = estimateShift(now, before.profile, bothMasks, area) ?: return ReusePlan.Full("no-shift")

    val bands = checkBands(now, before, area, mask, dy)
    val strips = stripsOf(bands, area)
    val reused = bands.flatMap { it.lines.orEmpty() }.distinct()
    if (strips.isNotEmpty()) {
        if (reused.isEmpty()) return ReusePlan.Full("nothing-unchanged")
        if (area.height - strips.sumOf { it.height } < area.height * MIN_REUSED_FRACTION) return ReusePlan.Full("little-unchanged")
    }
    return ReusePlan.Partial(dy, reused, strips)
}
