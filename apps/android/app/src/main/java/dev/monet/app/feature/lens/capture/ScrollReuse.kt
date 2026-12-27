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
 * What the last read saw: its frame, every line OCR found (before any filtering), the rows that were
 * actually recognized ([covered]) and the areas the Lens's own controls hid ([mask], capture pixels).
 */
class ReadMemory(
    val profile: FrameProfile,
    val lines: List<KeptLine>,
    val covered: Strip,
    val mask: List<SelRect>,
)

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
    var best: Int? = null
    var bestScore = 0f
    for (dy in -reach..reach) {
        var inliers = 0
        var compared = 0
        var score = 0f
        for (row in rows) {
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
        if (inliers < MIN_SEARCH_INLIERS || inliers < compared * MIN_INLIER_FRACTION) continue
        if (score > bestScore) {
            best = dy
            bestScore = score
        }
    }
    return best
}

// ---- Verification ----------------------------------------------------------------------------

/** Rows averaged together when verifying: about a glyph, so one changed character is not diluted by a long block. */
private const val VERIFY_WINDOW = 8

/**
 * How much any bin may differ over any window of rows for content to count as unchanged, as a
 * share of the contrast drawn there. On the synthetic frames of the tests, the same text resampled
 * a third of a pixel off differs by up to 0.07 of its contrast, one changed character by 0.4.
 */
private const val VERIFY_SHARE = 0.16f

/** Bounds of that limit in luma: noise on a near-flat area, and a cap for black-on-white text. */
private const val VERIFY_FLOOR = 5f
private const val VERIFY_CEILING = 30f

/** Sub-pixel shifts tried around the estimate: screen scrolls land on thirds of a capture pixel. */
private val FINE_STEPS = listOf(0f, -1f / 3, 1f / 3, -2f / 3, 2f / 3, -1f, 1f)

/**
 * How different [rows] of [now] are from the rows [shift] above them in [before]: the worst
 * bin-and-window mean difference as a multiple of what is allowed there, so up to 1 is unchanged.
 * Infinite when that cannot be checked (outside what was read, or text where the controls hid the
 * old frame). Stops early once over [limit].
 */
internal fun difference(
    now: FrameProfile,
    before: ReadMemory,
    oldMask: Mask,
    newMask: Mask,
    rows: IntRange,
    shift: Float,
    limit: Float = 1f,
): Float {
    val covered = before.covered
    if (rows.first - shift < covered.top || rows.last - shift > covered.bottom - 1) return Float.POSITIVE_INFINITY
    var worst = 0f
    val window = minOf(VERIFY_WINDOW, rows.count())
    val recent = FloatArray(window)
    val contrasts = IntArray(window)
    for (bin in 0 until now.bins) {
        recent.fill(0f)
        contrasts.fill(0)
        var sum = 0f
        var n = 0
        for (row in rows) {
            val old = row - shift
            var d = 0f
            var contrast = 0
            if (!newMask.covers(row, bin)) {
                if (oldMask.covers(floor(old).toInt(), bin) || oldMask.covers(ceil(old).toInt(), bin)) {
                    // Hidden last time: only known to be the same when there is nothing there now.
                    if (!now.isFlat(row, bin)) return Float.POSITIVE_INFINITY
                } else {
                    d = abs(now.mean(row, bin) - before.profile.meanAt(old, bin))
                    contrast = max(now.range(row, bin), before.profile.range(floor(old).toInt(), bin))
                }
            }
            sum += d - recent[n % window]
            recent[n % window] = d
            contrasts[n % window] = contrast
            n++
            if (n >= window) {
                val allowed = (contrasts.max() * VERIFY_SHARE).coerceIn(VERIFY_FLOOR, VERIFY_CEILING)
                val ratio = sum / window / allowed
                if (ratio > worst) {
                    worst = ratio
                    if (worst > limit) return worst
                }
            }
        }
    }
    return worst
}

// ---- Planning --------------------------------------------------------------------------------

/** OCR boxes may reach a little into the blank rows around their glyphs. */
private const val BOX_SLACK = 4

/** Blank rows taken along with a strip, as a margin for OCR. */
private const val STRIP_PADDING = 12
private const val MAX_STRIPS = 3
private const val MAX_READ_FRACTION = 0.6f

private class Band(val rows: Strip, val lines: List<KeptLine>?)

private fun KeptLine.under(regions: List<SelRect>): Boolean =
    regions.any { left < it.right && right > it.left && top < it.bottom && bottom > it.top }

/**
 * The lines of [band] as they were last time, moved into place, or null when the band has to be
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
): List<KeptLine>? {
    if (band.top <= area.top || band.bottom >= area.bottom) return null
    val oldMask = Mask(before.mask, now.bins)
    val newMask = Mask(mask, now.bins)
    // One blank row either side must match too, so the old content did not go on further.
    val rows = band.top - 1..band.bottom
    var shift = 0f
    var best = 1f
    var found = false
    for (candidate in FINE_STEPS.map { dy + it } + 0f) {
        val d = difference(now, before, oldMask, newMask, rows, candidate, best)
        if (d <= best) {
            found = true
            best = d
            shift = candidate
        }
    }
    if (!found) return null

    val lines = mutableListOf<KeptLine>()
    for (old in before.lines) {
        val moved = old.copy(top = old.top + shift, bottom = old.bottom + shift)
        if (moved.bottom <= band.top + BOX_SLACK || moved.top >= band.bottom - BOX_SLACK) continue
        val inside = moved.top >= band.top - BOX_SLACK && moved.bottom <= band.bottom + BOX_SLACK
        if (!inside || old.under(before.mask) || moved.under(mask)) return null
        lines += moved
    }
    return lines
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

/**
 * Decides what of the new frame [now] still has to be recognized. A line is reused only when the
 * pixels of its whole rows, across the full width, are the ones it was read from, so a wrong shift
 * estimate costs speed, never a wrong text. [area] is the content rows of the frame.
 */
fun planReuse(now: FrameProfile, before: ReadMemory?, area: Strip, mask: List<SelRect>): ReusePlan {
    if (before == null) return ReusePlan.Full("first")
    if (before.profile.width != now.width || before.profile.height != now.height) return ReusePlan.Full("size")
    val newMask = Mask(mask, now.bins)
    val bothMasks = Mask(mask + before.mask, now.bins)
    val dy = estimateShift(now, before.profile, bothMasks, area) ?: return ReusePlan.Full("no shift")

    var bands = inkBands(now, newMask, area).map { Band(it, reuse(it, now, before, mask, area, dy)) }
    var strips = stripsOf(bands, area)
    // Every OCR call has a fixed cost: close the smallest gap rather than make many small calls.
    while (strips.size > MAX_STRIPS) {
        val k = (0 until strips.size - 1).minBy { strips[it + 1].top - strips[it].bottom }
        val from = strips[k].top
        val to = strips[k + 1].bottom
        bands = bands.map { if (it.rows.top >= from && it.rows.bottom <= to) Band(it.rows, null) else it }
        strips = stripsOf(bands, area)
    }
    if (strips.sumOf { it.height } > area.height * MAX_READ_FRACTION) return ReusePlan.Full("too much new")
    return ReusePlan.Partial(dy, bands.flatMap { it.lines.orEmpty() }.distinct(), strips)
}
