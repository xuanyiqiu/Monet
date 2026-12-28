package dev.monet.app.feature.lens

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LensStateTest {
    @Test
    fun `an open pill near the bottom is lifted to fit`() {
        assertEquals(1000, pillTop(collapsedY = 1000, pillHeight = 900, bottomLimit = 2300))
        assertEquals(1400, pillTop(collapsedY = 2000, pillHeight = 900, bottomLimit = 2300))
        assertEquals(0, pillTop(collapsedY = 100, pillHeight = 900, bottomLimit = 800))
    }

    @Test
    fun `lines per step stays within bounds`() {
        assertEquals(MIN_LINES_PER_STEP, stepLines(1, -1))
        assertEquals(3, stepLines(2, +1))
        assertEquals(MAX_LINES_PER_STEP, stepLines(MAX_LINES_PER_STEP, +1))
    }

    @Test
    fun `state updates are visible to collectors`() {
        LensState.update { LensUiState(running = true, mode = LensMode.SELECT, linesPerStep = 4) }
        assertEquals(LensMode.SELECT, LensState.state.value.mode)
        LensState.update { it.copy(running = false) }
        assertFalse(LensState.state.value.running)
    }
}
