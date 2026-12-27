package dev.monet.app.feature.lens.capture

import dev.monet.app.feature.lens.capture.FrameGate.Event
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Test

/** The gate keeps watching the page while the Lens draws over it: frames of a page of text with our windows on them. */
class OwnWindowsTest {
    private val page = page(paragraphs = 30)

    /** What the Lens has on screen: the highlighted boxes and the card, in screen pixels. */
    private class Windows(val boxes: List<SelRect> = emptyList(), val card: SelRect? = null, val cardText: Int = 0)

    private val bottomCard = SelRect(36, 1500, 1044, 2250)
    private val bottomZone = SelRect(0, 1400, SCREEN_W, SCREEN_H)
    private val topZone = SelRect(0, 0, SCREEN_W, 950)

    /** The boxes around the first paragraphs on a page scrolled by [scroll]. */
    private fun boxes(scroll: Int, count: Int = 2) = page.chunked(2).map { lines ->
        SelRect(lines.minOf { it.left } - 10, lines.first().top - scroll - 10, lines.maxOf { it.right } + 10, lines.last().bottom - scroll + 10)
    }.filter { it.top > TOOLBAR_BOTTOM }.take(count)

    /** A captured frame: the page scrolled by [scroll] with [windows] drawn over it. */
    private fun frame(scroll: Int, windows: Windows = Windows()): ByteArray {
        val luma = render(page, scroll).luma.copyOf()
        for (y in 0 until SIZE.height) {
            val sy = (y * SCALE).roundToInt()
            for (x in 0 until SIZE.width) {
                val sx = (x * SCALE).roundToInt()
                val at = y * SIZE.width + x
                var v = luma[at].toInt() and 0xFF
                if (windows.boxes.any { sx >= it.left && sx < it.right && sy >= it.top && sy < it.bottom }) v = (v * 0.72f + 102 * 0.28f).roundToInt()
                val card = windows.card
                if (card != null && sx >= card.left && sx < card.right && sy >= card.top && sy < card.bottom) {
                    v = if (windows.cardText > 0 && (sy / 40) % 2 == 0 && (sx / 30 + windows.cardText) % 3 == 0) 230 else 35
                }
                luma[at] = v.toByte()
            }
        }
        return FrameGate.signatureOf(Frame(luma, SIZE.width, SIZE.height).profile())
    }

    private fun cells(vararg regions: SelRect?) = FrameGate.cellsIn(regions.filterNotNull(), SCREEN_W, SCREEN_H)

    private fun FrameGate.tell(now: Long, boxes: List<SelRect>, zone: SelRect?) =
        ownWindows(now, cells(zone), FrameGate.cellsIn(boxes, SCREEN_W, SCREEN_H))

    /** A gate that has read the page at [scroll] and put the card and the highlight up at time 0. */
    private fun shown(scroll: Int = 0, count: Int = 2): FrameGate {
        val gate = FrameGate()
        gate.expect(frame(scroll))
        gate.tell(0, boxes(scroll, count), bottomZone)
        return gate
    }

    private fun ours(scroll: Int = 0, count: Int = 2, text: Int = 1) = Windows(boxes(scroll, count), bottomCard, text)

    @Test
    fun `our own windows appearing are not the page moving`() {
        for (count in listOf(1, 2, 20)) {
            val gate = shown(count = count)
            for ((at, windows) in listOf(20L to Windows(card = bottomCard), 40L to ours(count = count), 900L to ours(count = count, text = 2))) {
                assertEquals("count $count at $at", Event.NONE, gate.onFrame(frame(0, windows), at))
            }
            assertEquals(Event.NONE, gate.recheck(2_000))
        }
    }

    @Test
    fun `a scroll starting right after the card appears is seen at once`() {
        val gate = shown()
        assertEquals(Event.NONE, gate.onFrame(frame(0, ours()), 30))
        // The highlight stays where it was drawn while the page moves under it.
        assertEquals(Event.MOVING, gate.onFrame(frame(90, ours(0)), 60))
    }

    @Test
    fun `a scroll is seen with everything highlighted`() {
        val gate = shown(count = 20)
        gate.onFrame(frame(0, ours(count = 20)), 30)
        assertEquals(Event.MOVING, gate.onFrame(frame(90, ours(0, count = 20)), 60))
    }

    @Test
    fun `the tail of a fling that ends just after we drew is not lost`() {
        // The page was read while still creeping: 40 px short of where it stops, within a moment of showing.
        val gate = shown()
        assertEquals(Event.MOVING, gate.onFrame(frame(40, ours(0)), 100))
        assertEquals(Event.NONE, gate.onTick(200))
        assertEquals(Event.SETTLED, gate.onTick(500))
    }

    @Test
    fun `a scroll that happened between the read and the first frame with our windows is seen`() {
        val gate = shown()
        assertEquals(Event.MOVING, gate.onFrame(frame(200, ours(0)), 500))
    }

    @Test
    fun `a translation arriving in the middle of a scroll does not hide it`() {
        val gate = shown()
        gate.onFrame(frame(0, ours()), 30)
        // The card's text changes; the windows cover the same cells, so nothing is reset.
        assertEquals(false, gate.tell(1_000, boxes(0), bottomZone))
        assertEquals(Event.MOVING, gate.onFrame(frame(120, ours(0, text = 2)), 1_010))
    }

    @Test
    fun `a translation arriving on a still page causes no read`() {
        val gate = shown()
        gate.onFrame(frame(0, ours(text = 1)), 30)
        for ((i, at) in listOf(600L, 610L, 620L).withIndex()) {
            assertEquals(Event.NONE, gate.onFrame(frame(0, ours(text = i + 2)), at))
        }
    }

    @Test
    fun `a card that grows causes no read`() {
        val gate = shown()
        val small = Windows(boxes(0), SelRect(36, 2000, 1044, 2250), 1)
        assertEquals(Event.NONE, gate.onFrame(frame(0, small), 30))
        assertEquals(Event.NONE, gate.onFrame(frame(0, ours(text = 2)), 1_000))
    }

    @Test
    fun `a card changing side causes no read, and a scroll after it is seen`() {
        val gate = shown()
        gate.onFrame(frame(0, ours()), 30)
        val atTop = Windows(boxes(0), SelRect(36, 100, 1044, 850), 1)
        gate.tell(1_000, boxes(0), topZone)
        // It is drawn a little later; until then either place may hold it.
        assertEquals(Event.NONE, gate.onFrame(frame(0, ours()), 1_010))
        assertEquals(Event.NONE, gate.onFrame(frame(0, atTop), 1_050))
        assertEquals(Event.NONE, gate.onFrame(frame(0, atTop), 1_600))
        assertEquals(Event.MOVING, gate.onFrame(frame(120, atTop), 1_700))
    }

    @Test
    fun `a page that moved and stopped while almost all was covered is found afterwards`() {
        val gate = shown()
        gate.onFrame(frame(0, ours()), 30)
        gate.tell(1_000, boxes(0), topZone)
        // Both card areas are left out during the change: too little to judge by.
        val atTop = Windows(boxes(0), SelRect(36, 100, 1044, 850), 1)
        val moved = frame(300, atTop)
        val during = gate.onFrame(moved, 1_010)
        if (during == Event.NONE) assertEquals(Event.MOVING, gate.recheck(1_500))
    }

    @Test
    fun `the highlight moving to the next lines and going away cause no read`() {
        val gate = shown()
        gate.onFrame(frame(0, ours()), 30)
        val next = boxes(0, 4).drop(2)
        gate.tell(1_000, next, bottomZone)
        assertEquals(Event.NONE, gate.onFrame(frame(0, ours()), 1_010))
        assertEquals(Event.NONE, gate.onFrame(frame(0, Windows(next, bottomCard, 1)), 1_050))
        gate.tell(2_000, emptyList(), null)
        assertEquals(Event.NONE, gate.onFrame(frame(0), 2_050))
        assertEquals(Event.NONE, gate.recheck(3_000))
    }
}
