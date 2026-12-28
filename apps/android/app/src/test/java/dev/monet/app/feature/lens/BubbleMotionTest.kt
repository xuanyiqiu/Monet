package dev.monet.app.feature.lens

import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

private const val SLOP = 16f
private val BOUNDS = BubbleBounds(left = 0, top = 100, right = 932, bottom = 2200)

class BubbleMotionTest {
    private fun gesture(windowX: Int = 932, windowY: Int = 800, rawX: Float = 1000f, rawY: Float = 870f) =
        BubbleGesture(SLOP).apply { down(rawX, rawY, BubblePoint(windowX, windowY), 0) }

    /**
     * A window that only catches up [lag] events late, as WindowManager does. What is asked of it
     * must depend on the finger alone, never on where the window has got to.
     */
    private fun drive(finger: List<Pair<Float, Float>>, lag: Int) {
        val g = gesture(windowX = 400, windowY = 800, rawX = finger[0].first, rawY = finger[0].second)
        val queue = ArrayDeque<BubblePoint>()
        var window = BubblePoint(400, 800)
        finger.drop(1).forEachIndexed { i, (x, y) ->
            assertTrue(g.move(x, y, (i + 1) * 8L))
            val asked = g.position(BOUNDS)
            val exact = BOUNDS.clamp(400 + x - finger[0].first, 800 + y - finger[0].second)
            assertEquals("event $i, window still at $window", exact, asked)
            queue.addLast(asked)
            if (queue.size > lag) window = queue.removeFirst()
        }
        while (queue.isNotEmpty()) window = queue.removeFirst()
        val (x, y) = finger.last()
        assertEquals(BOUNDS.clamp(400 + x - finger[0].first, 800 + y - finger[0].second), window)
    }

    @Test
    fun `a window lagging behind the finger does not feed back into the position`() {
        drive(listOf(500f to 870f) + (1..60).map { (500f - it * 13.3f) to (870f + it * 11.7f) }, lag = 5)
    }

    @Test
    fun `fast alternating moves stay under the finger`() {
        drive(listOf(500f to 870f) + (1..80).map { (if (it % 2 == 0) 800f else 200f) to (if (it % 2 == 0) 1400f else 500f) }, lag = 3)
    }

    @Test
    fun `fractions do not accumulate into drift`() {
        val g = gesture(windowX = 100, windowY = 500, rawX = 200f, rawY = 600f)
        for (i in 1..1000) g.move(200f + i * 0.4f, 600f + i * 0.4f, i.toLong())
        assertEquals(BubblePoint(500, 900), g.position(BOUNDS))
    }

    @Test
    fun `past the edges the window stops, and coming back it is under the finger again`() {
        val g = gesture(windowX = 400, windowY = 800, rawX = 500f, rawY = 870f)
        g.move(5000f, -900f, 10)
        assertEquals(BubblePoint(932, 100), g.position(BOUNDS))
        g.move(510f, 880f, 20)
        assertEquals(BubblePoint(410, 810), g.position(BOUNDS))
    }

    @Test
    fun `movement within the slop is a tap`() {
        val g = gesture()
        assertFalse(g.move(1008f, 876f, 20))
        assertEquals(BubbleGesture.Release.Tap, g.up(50))
    }

    @Test
    fun `a drag never taps or long presses, even when it returns to where it began`() {
        val g = gesture()
        assertTrue(g.move(900f, 870f, 20))
        assertFalse(g.longPress())
        g.move(1000f, 870f, 400)
        assertTrue(g.up(500) is BubbleGesture.Release.Drag)
    }

    @Test
    fun `after a long press the bubble neither drags nor taps`() {
        val g = gesture()
        assertTrue(g.longPress())
        assertFalse(g.move(400f, 400f, 600))
        assertEquals(BubbleGesture.Release.Nothing, g.up(700))
    }

    @Test
    fun `a cancelled touch does nothing more`() {
        val g = gesture()
        g.cancel()
        assertFalse(g.move(400f, 400f, 20))
        assertEquals(BubbleGesture.Release.Nothing, g.up(30))
    }

    @Test
    fun `closing the pill mid drag shifts the start with the window`() {
        val g = gesture(windowX = 300, windowY = 800)
        g.move(950f, 870f, 10)
        g.shift(632, 0)
        assertEquals(BubblePoint(882, 800), g.position(BOUNDS))
    }

    @Test
    fun `velocity comes from the last stretch of the path`() {
        val g = gesture()
        for (i in 1..20) g.move(1000f - i * 16f, 870f, i * 16L)
        val release = g.up(20 * 16L) as BubbleGesture.Release.Drag
        assertEquals(-1000f, release.vx, 1f)
        assertEquals(0f, release.vy, 1f)
    }

    @Test
    fun `a finger that stopped before lifting has no velocity`() {
        val g = gesture()
        g.move(700f, 870f, 16)
        assertEquals(BubbleGesture.Release.Drag(0f, 0f), g.up(400))
    }

    @Test
    fun `release goes to the nearest side and a fling can carry it across`() {
        val from = BubblePoint(600, 800)
        assertEquals(BubblePoint(932, 800), flingTarget(from, 0f, 0f, BOUNDS))
        assertEquals(BubblePoint(0, 800), flingTarget(from, -3000f, 0f, BOUNDS))
        assertEquals(BubblePoint(0, 800), flingTarget(BubblePoint(200, 800), 0f, 0f, BOUNDS))
        assertEquals(2200, flingTarget(from, 0f, 50_000f, BOUNDS).y)
        assertEquals(100, flingTarget(from, 0f, -50_000f, BOUNDS).y)
    }

    @Test
    fun `the spring starts at the release point, stays on screen and arrives`() {
        val from = BubblePoint(600, 800)
        val to = BubblePoint(932, 900)
        val spring = BubbleSpring(from, vx = 4000f, vy = 0f, to = to)
        assertEquals(from, spring.at(0f, BOUNDS))
        var t = 0f
        var last = from
        while (!spring.settled(t)) {
            t += 1f / 60
            last = spring.at(t, BOUNDS)
            assertTrue(last.x <= BOUNDS.right)
        }
        assertTrue("took $t s", t < 0.6f)
        assertTrue(abs(last.x - to.x) <= 1 && abs(last.y - to.y) <= 1)
    }
}
