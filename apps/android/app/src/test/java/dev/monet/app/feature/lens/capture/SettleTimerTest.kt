package dev.monet.app.feature.lens.capture

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The controller arms its settle timer on MOVING and stops it when [FrameGate.isMoving] turns false. */
class SettleTimerTest {
    private val cells = FrameGate.COLS * FrameGate.ROWS
    private fun frame(changed: Int = 0) = ByteArray(cells) { if (it < changed) 200.toByte() else 10 }

    @Test
    fun `a static screen never needs the timer`() {
        val g = FrameGate()
        g.onFrame(frame(), 0)
        g.onFrame(frame(), 100)
        assertFalse(g.isMoving)
    }

    @Test
    fun `timer is needed from moving until settled`() {
        val g = FrameGate()
        g.onFrame(frame(), 0)
        g.onFrame(frame(cells / 2), 100)
        assertTrue(g.isMoving)
        g.onTick(500)
        assertFalse(g.isMoving)
    }

    @Test
    fun `timer stops after restless`() {
        val g = FrameGate(maxMovingMs = 1_000)
        g.onFrame(frame(), 0)
        g.onFrame(frame(cells / 2), 100)
        var t = 100L
        while (t < 1_300) {
            g.onFrame(frame(300 + (t % 7).toInt() * 100), t)
            t += 50
        }
        g.onTick(1_300)
        assertFalse(g.isMoving)
    }

    @Test
    fun `resuming after our own screen cancels the need for a timer`() {
        val g = FrameGate()
        g.onFrame(frame(), 0)
        g.onFrame(frame(cells / 2), 100)
        g.resume(200)
        assertFalse(g.isMoving)
    }
}
