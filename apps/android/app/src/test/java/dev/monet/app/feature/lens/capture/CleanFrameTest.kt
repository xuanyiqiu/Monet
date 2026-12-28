package dev.monet.app.feature.lens.capture

import org.junit.Assert.assertEquals
import org.junit.Test

class CleanFrameTest {
    private fun ms(value: Long) = value * 1_000_000

    private fun choose(drawn: Long?, frame: Long?, now: Long) =
        chooseFrame(drawn?.let(::ms), frame?.let(::ms), ms(now), requestedAt = ms(10))

    @Test
    fun `a still page whose frame was composed just before the drawing was confirmed is clean`() {
        assertEquals(FrameChoice.WAIT, choose(drawn = 50, frame = 45, now = 60))
        assertEquals(FrameChoice.CLEAN, choose(drawn = 50, frame = 45, now = 170))
    }

    @Test
    fun `a frame from before the change was asked for is never clean`() {
        assertEquals(FrameChoice.WAIT, choose(drawn = 50, frame = 5, now = 400))
        assertEquals(FrameChoice.WAIT, choose(drawn = 50, frame = null, now = 400))
        assertEquals(FrameChoice.DOUBTFUL, choose(drawn = 50, frame = 5, now = 610))
    }

    @Test
    fun `without the drawing confirmed the frame is doubtful at the limit`() {
        assertEquals(FrameChoice.WAIT, choose(drawn = null, frame = 500, now = 550))
        assertEquals(FrameChoice.DOUBTFUL, choose(drawn = null, frame = 500, now = 610))
    }

    @Test
    fun `a late confirmation still gets its settle time`() {
        assertEquals(FrameChoice.WAIT, choose(drawn = 580, frame = 570, now = 650))
        assertEquals(FrameChoice.CLEAN, choose(drawn = 580, frame = 570, now = 700))
    }
}
