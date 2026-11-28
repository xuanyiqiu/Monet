package dev.monet.app.feature.lens.capture

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptureHoldsTest {
    @Test
    fun `releasing an older hold keeps a newer one`() {
        val holds = CaptureHolds()
        val first = holds.acquire()
        val second = holds.acquire()
        holds.release(first)
        assertTrue(holds.isHeld)
        holds.release(second)
        assertFalse(holds.isHeld)
    }

    @Test
    fun `releasing twice is harmless and does not drop another hold`() {
        val holds = CaptureHolds()
        val first = holds.acquire()
        val second = holds.acquire()
        assertTrue(holds.release(first))
        assertFalse(holds.release(first))
        assertTrue(holds.isHeld)
        holds.release(second)
        assertFalse(holds.isHeld)
    }

    @Test
    fun `a hold object releases once`() {
        var releases = 0
        val hold = CaptureHold { releases++ }
        hold.release()
        hold.release()
        assertTrue(releases == 1)
    }
}
