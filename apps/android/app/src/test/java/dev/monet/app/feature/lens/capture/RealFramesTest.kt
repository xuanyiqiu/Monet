package dev.monet.app.feature.lens.capture

import java.util.zip.GZIPInputStream
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Calibration on real captures (luma of 720 x 1600 frames of a Chrome page of Chinese text on the
 * emulator), taken one swipe apart: what is unchanged must be reused, a changed glyph must not.
 */
class RealFramesTest {
    private val size = CaptureSize(720, 1600, 1080, 2400)
    private val area = contentStrip(size, 136, 2400 - 63)
    private val mask = toCapture(size, listOf(SelRect(954, 936, 1080, 1062)))

    private fun load(name: String): ByteArray =
        GZIPInputStream(requireNotNull(javaClass.getResourceAsStream("/frames/$name.luma.gz"))).use { it.readBytes() }

    private fun profile(luma: ByteArray): FrameProfile {
        val builder = FrameProfile.Builder(720, 1600)
        for (y in 0 until 1600) builder.addRow(y) { x -> luma[y * 720 + x].toInt() and 0xFF }
        return builder.build()
    }

    private fun memory(profile: FrameProfile) = ReadMemory(profile, emptyList(), listOf(area), mask)

    private fun dy(now: FrameProfile, before: FrameProfile) = requireNotNull(estimateShift(now, before, Mask(mask + mask, now.bins), area))

    /** Whether the rows were on screen last time too, clear of the edges and of the bubble then and now. */
    private fun comparable(band: Strip, shift: Int): Boolean {
        val bubble = mask.single()
        fun underBubble(top: Int, bottom: Int) = top < bubble.bottom && bottom > bubble.top
        val top = band.top - shift
        val bottom = band.bottom - shift
        return band.top > area.top && band.bottom < area.bottom && top > area.top + 2 && bottom < area.bottom - 2 &&
            !underBubble(band.top, band.bottom) && !underBubble(top, bottom)
    }

    /** The measure itself at the best shift, without stopping at the limit. */
    private fun measure(now: FrameProfile, before: FrameProfile, band: Strip, shift: Int): Float {
        val oldMask = Mask(mask, now.bins)
        return ((-4..4).map { shift + it / 3f } + 0f).minOf {
            difference(now, memory(before), oldMask, oldMask, band.top - 1..band.bottom, it, stopAt = 1000f)
        } * DIFFERENCE_LIMIT
    }

    private fun checkPair(from: String, to: String) {
        val before = profile(load(from))
        val now = profile(load(to))
        val shift = dy(now, before)
        val bands = checkBands(now, memory(before), area, mask, shift)
        bands.forEach { println("$from->$to dy=$shift ${it.rows} ${it.why.ifEmpty { "reused" }} ${"%.3f".format(it.difference)}") }
        val wanted = bands.filter { comparable(it.rows, shift) }
        println("$from->$to unchanged " + wanted.map { "%.3f".format(measure(now, before, it.rows, shift)) })
        assertTrue("$from->$to nothing to compare", wanted.size >= 4)
        assertTrue("$from->$to " + wanted.filter { it.lines == null }.map { "${it.rows} ${it.why} ${it.difference}" }, wanted.all { it.lines != null })
    }

    @Test
    fun `every unchanged band of a real scroll is reused`() {
        checkPair("f00", "f01")
        checkPair("f01", "f02")
        checkPair("f06", "f07")
    }

    private class Cell(val top: Int, val left: Int, val width: Int)

    /** The full-width glyph cells of the page's lines: they start at column 48, 35 apart. */
    private fun cell(band: Strip, index: Int) = Cell(band.top, 48 + index * 35, 35)

    private fun swapped(luma: ByteArray, to: Cell, from: Cell, height: Int): ByteArray {
        val out = luma.copyOf()
        for (row in -2 until height + 2) {
            for (x in 0 until to.width) out[(to.top + row) * 720 + to.left + x] = luma[(from.top + row) * 720 + from.left + x]
        }
        return out
    }

    @Test
    fun `one glyph swapped for another is rejected, however alike the two are`() {
        val before = profile(load("f00"))
        val frame = load("f01")
        val now = profile(frame)
        val shift = dy(now, before)
        val lines = inkBands(now, Mask(mask, now.bins), area)
        // Lines of the page, two per paragraph.
        val (one, two, four) = Triple(lines[0], lines[2], lines[6])
        val (five, seven) = lines[8] to lines[12]
        val swaps = listOf(
            "big for too" to Triple(two, cell(two, 12), cell(four, 16)),
            "big for sky" to Triple(two, cell(two, 12), cell(two, 2)),
            "he for ground" to Triple(five, cell(five, 1), cell(seven, 1)),
            "comma for full stop" to Triple(one, cell(one, 7), cell(one, 15)),
            "full stop for comma" to Triple(one, cell(one, 15), cell(one, 7)),
            "digit" to Triple(one, Cell(one.top, 29, 19), Cell(seven.top, 29, 19)),
        )
        for ((name, swap) in swaps) {
            val (band, target, source) = swap
            val changed = profile(swapped(frame, target, source, band.height))
            val checked = checkBands(changed, memory(before), area, mask, shift).single { it.rows.top < band.bottom && it.rows.bottom > band.top }
            println("swap $name ${checked.why} ${"%.3f".format(measure(changed, before, checked.rows, shift))}")
            assertTrue("$name was reused (${checked.difference})", checked.lines == null)
        }
    }
}
