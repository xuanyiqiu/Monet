package dev.monet.app.feature.lens.capture

import kotlin.math.floor

/** Width of a column bin, in capture pixels: about one glyph, so a changed character still shows. */
internal const val BIN_WIDTH = 16

/** A bin whose pixels span no more than this much luma, along one row, holds no text. */
private const val FLAT_RANGE = 16

/** The right edge is left out of every comparison: a scrollbar lives there and moves on its own. */
private const val SCROLLBAR_WIDTH = 16

/**
 * One captured frame as luma, with a summary of every row: the mean of each [BIN_WIDTH] column bin
 * (smoothed over three rows) to search for a scroll with, and the span of luma inside it, which
 * says where the blank rows are. The last [SCROLLBAR_WIDTH] columns are not summarised.
 */
class FrameProfile private constructor(
    val width: Int,
    val height: Int,
    private val luma: ByteArray,
    private val mean: FloatArray,
    private val range: ByteArray,
) {
    /** Columns that take part in comparisons. */
    val usableWidth: Int = usable(width)
    val bins: Int = binsFor(usableWidth)

    fun luma(row: Int, x: Int): Int = luma[row * width + x].toInt() and 0xFF

    fun mean(row: Int, bin: Int): Float = mean[row * bins + bin]

    /** The mean at a fractional row, clamped to the frame. */
    fun meanAt(row: Float, bin: Int): Float {
        val low = floor(row).toInt().coerceIn(0, height - 1)
        val high = (low + 1).coerceAtMost(height - 1)
        val t = (row - low).coerceIn(0f, 1f)
        return mean(low, bin) * (1f - t) + mean(high, bin) * t
    }

    /** Lightest minus darkest pixel of the bin on this row: the contrast of what is drawn there. */
    fun range(row: Int, bin: Int): Int = range[row * bins + bin].toInt() and 0xFF

    fun isFlat(row: Int, bin: Int): Boolean = range(row, bin) <= FLAT_RANGE

    /** Collects the rows of a frame. */
    class Builder(private val width: Int, private val height: Int) {
        private val compared = usable(width)
        private val bins = binsFor(compared)
        private val luma = ByteArray(width * height)
        private val raw = FloatArray(bins * height)
        private val ranges = ByteArray(bins * height)

        /** [pixels] holds row [y] as ARGB, starting at [offset]. */
        fun addArgbRow(y: Int, pixels: IntArray, offset: Int) {
            val row = y * width
            for (x in 0 until width) {
                val p = pixels[offset + x]
                luma[row + x] = ((((p shr 16) and 0xFF) * 77 + ((p shr 8) and 0xFF) * 150 + (p and 0xFF) * 29) shr 8).toByte()
            }
            summarise(y)
        }

        fun addRow(y: Int, value: (x: Int) -> Int) {
            for (x in 0 until width) luma[y * width + x] = value(x).toByte()
            summarise(y)
        }

        private fun summarise(y: Int) {
            for (bin in 0 until bins) {
                var sum = 0
                var lowest = 255
                var highest = 0
                val start = bin * BIN_WIDTH
                val end = minOf(start + BIN_WIDTH, compared)
                for (x in start until end) {
                    val v = luma[y * width + x].toInt() and 0xFF
                    sum += v
                    if (v < lowest) lowest = v
                    if (v > highest) highest = v
                }
                raw[y * bins + bin] = sum.toFloat() / (end - start)
                ranges[y * bins + bin] = (highest - lowest).toByte()
            }
        }

        fun build(): FrameProfile {
            val smooth = FloatArray(raw.size)
            for (y in 0 until height) {
                val above = maxOf(y - 1, 0) * bins
                val below = minOf(y + 1, height - 1) * bins
                val here = y * bins
                for (bin in 0 until bins) {
                    smooth[here + bin] = (raw[above + bin] + 2f * raw[here + bin] + raw[below + bin]) / 4f
                }
            }
            return FrameProfile(width, height, luma, smooth, ranges)
        }
    }

    private companion object {
        fun usable(width: Int): Int = if (width > 4 * SCROLLBAR_WIDTH) width - SCROLLBAR_WIDTH else width

        fun binsFor(width: Int): Int = (width + BIN_WIDTH - 1) / BIN_WIDTH
    }
}
