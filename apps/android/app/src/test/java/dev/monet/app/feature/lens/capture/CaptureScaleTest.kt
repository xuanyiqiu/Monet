package dev.monet.app.feature.lens.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptureScaleTest {
    @Test
    fun `a 1080 wide screen is captured at 720 keeping its aspect`() {
        val size = captureSizeFor(1080, 2400)
        assertEquals(720, size.width)
        assertEquals(1600, size.height)
        assertEquals(1.5f, size.scaleX, 0.0001f)
        assertEquals(1.5f, size.scaleY, 0.0001f)
    }

    @Test
    fun `a small screen is never upscaled`() {
        val size = captureSizeFor(480, 800)
        assertEquals(480, size.width)
        assertEquals(800, size.height)
        assertTrue(size.isIdentity)
        val line = ScreenLine("a", 10, 20, 30, 40)
        assertEquals(line, size.toScreen(line))
    }

    @Test
    fun `odd sizes round to whole pixels and stay on screen`() {
        val size = captureSizeFor(1081, 2403)
        assertEquals(720, size.width)
        assertEquals(1601, size.height)
        val mapped = size.toScreen(ScreenLine("x", 0, 0, 720, 1601))
        assertEquals(0, mapped.left)
        assertEquals(1081, mapped.right)
        assertEquals(2403, mapped.bottom)
    }

    @Test
    fun `boxes map back to screen coordinates with one factor`() {
        val size = captureSizeFor(1440, 3120)
        assertEquals(720, size.width)
        val mapped = size.toScreen(ScreenLine("hi", 100, 200, 300, 260))
        assertEquals(ScreenLine("hi", 200, 400, 600, 520), mapped)
    }

    @Test
    fun `density stays proportional to the size`() {
        val size = captureSizeFor(1080, 2400)
        assertEquals(280, size.densityDpi(420))
    }
}
