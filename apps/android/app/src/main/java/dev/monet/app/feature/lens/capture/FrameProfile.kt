package dev.monet.app.feature.lens.capture

import kotlin.math.floor

/** Width of a column bin, in capture pixels: about one glyph, so a changed character still shows. */
internal const val BIN_WIDTH = 16

/** A bin whose pixels span no more than this much luma, along one row, holds no text. */
private const val FLAT_RANGE = 16

/**
 * A compact picture of one captured frame: for every row, the mean luma of each [BIN_WIDTH] column
 * bin (smoothed over three rows, so a shift by a fraction of a pixel changes little) and the span
 * of luma inside it. It is what two frames are compared by, and where blank rows are found.
 */
class FrameProfile private constructor(
    val width: Int,
    val height: Int,
    private val mean: FloatArray,
    private val range: ByteArray,
) {
    val bins: Int = binsFor(width)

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

    /** Collects the rows of a frame, top to bottom. */
    class Builder(private val width: Int, private val height: Int) {
        private val bins = binsFor(width)
        private val raw = FloatArray(bins * height)
        private val ranges = ByteArray(bins * height)

        /** [pixels] holds row [y] as ARGB, starting at [offset]. */
        fun addArgbRow(y: Int, pixels: IntArray, offset: Int) = addRow(y) { x ->
            val p = pixels[offset + x]
            (((p shr 16) and 0xFF) * 77 + ((p shr 8) and 0xFF) * 150 + (p and 0xFF) * 29) shr 8
        }

        fun addRow(y: Int, luma: (x: Int) -> Int) {
            for (bin in 0 until bins) {
                var sum = 0
                var lowest = 255
                var highest = 0
                val start = bin * BIN_WIDTH
                val end = binEnd(bin)
                for (x in start until end) {
                    val v = luma(x)
                    sum += v
                    if (v < lowest) lowest = v
                    if (v > highest) highest = v
                }
                set(y, bin, sum.toFloat() / (end - start), highest - lowest)
            }
        }

        private fun binEnd(bin: Int): Int = minOf((bin + 1) * BIN_WIDTH, width)

        private fun set(y: Int, bin: Int, value: Float, range: Int) {
            raw[y * bins + bin] = value
            ranges[y * bins + bin] = range.toByte()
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
            return FrameProfile(width, height, smooth, ranges)
        }
    }

    companion object {
        fun binsFor(width: Int): Int = (width + BIN_WIDTH - 1) / BIN_WIDTH
    }
}
