package dev.monet.app.feature.lens.capture

import org.junit.Assert.assertEquals
import org.junit.Test

class CleanFrameTest {
    private fun ms(value: Long) = value * 1_000_000

    private fun choose(drawn: Long?, frame: Long?, now: Long) =
        chooseFrame(drawn?.let(::ms), frame?.let(::ms), ms(now), startedAt = 0)

    @Test
    fun `a frame composed after the windows were drawn is clean once it has settled`() {
        assertEquals(FrameChoice.WAIT, choose(drawn = 40, frame = 55, now = 60))
        assertEquals(FrameChoice.CLEAN, choose(drawn = 40, frame = 55, now = 140))
    }

    @Test
    fun `an older frame is never clean, however long ago the change was`() {
        assertEquals(FrameChoice.WAIT, choose(drawn = 40, frame = 30, now = 400))
        assertEquals(FrameChoice.WAIT, choose(drawn = 40, frame = null, now = 400))
        assertEquals(FrameChoice.DOUBTFUL, choose(drawn = 40, frame = 30, now = 600))
    }

    @Test
    fun `a slow start waits for the drawing, up to the limit`() {
        assertEquals(FrameChoice.WAIT, choose(drawn = null, frame = 500, now = 550))
        assertEquals(FrameChoice.DOUBTFUL, choose(drawn = null, frame = 500, now = 600))
        assertEquals(FrameChoice.CLEAN, choose(drawn = 450, frame = 470, now = 560))
    }
}
