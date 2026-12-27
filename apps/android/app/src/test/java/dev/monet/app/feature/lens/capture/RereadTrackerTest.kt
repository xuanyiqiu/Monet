package dev.monet.app.feature.lens.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RereadTrackerTest {
    private val cells = FrameGate.COLS * FrameGate.ROWS
    private fun frame(changed: Int = 0) = ByteArray(cells) { if (it < changed) 200.toByte() else 10 }

    @Test
    fun `our own windows changing while moving still leaves the reread pending and the timer running`() {
        val gate = FrameGate()
        val tracker = RereadTracker()
        gate.onFrame(frame(), 0)
        assertEquals(FrameGate.Event.MOVING, gate.onFrame(frame(cells / 2), 100))
        tracker.onMoving()

        gate.resume(200)

        assertFalse(gate.isMoving)
        assertTrue(tracker.needsTimer(gate))
        assertEquals(FrameGate.Event.SETTLED, tracker.nextEvent(gate, 300))
    }

    @Test
    fun `done ends the pending reread`() {
        val gate = FrameGate()
        val tracker = RereadTracker()
        tracker.onMoving()
        tracker.done()
        assertFalse(tracker.pending)
        assertFalse(tracker.needsTimer(gate))
        assertEquals(FrameGate.Event.NONE, tracker.nextEvent(gate, 0))
    }

    @Test
    fun `while the gate sees motion the gate decides`() {
        val gate = FrameGate()
        val tracker = RereadTracker()
        gate.onFrame(frame(), 0)
        gate.onFrame(frame(cells / 2), 100)
        tracker.onMoving()
        assertEquals(FrameGate.Event.NONE, tracker.nextEvent(gate, 150))
        assertEquals(FrameGate.Event.SETTLED, tracker.nextEvent(gate, 500))
    }
}
