package dev.monet.app.feature.lens.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import dev.monet.app.R
import dev.monet.app.core.ui.UiText
import dev.monet.app.core.ui.uiText
import dev.monet.app.core.ui.uiPlural

class ReadingTest {
    private fun unit(i: Int) = ReadingUnit("u$i", "text $i", SelRect(0, i * 100, 500, i * 100 + 60), lineCount = 1)
    private fun session(count: Int, step: Int, index: Int = 0) =
        ReadingSession((0 until count).map(::unit), step, index)

    @Test
    fun `active window covers linesPerStep units and the rest are read or upcoming`() {
        val s = session(count = 7, step = 3, index = 3)
        assertEquals(listOf("u3", "u4", "u5"), s.active.map { it.id })
        assertEquals(listOf("u0", "u1", "u2"), s.read.map { it.id })
        assertEquals(listOf("u6"), s.upcoming().map { it.id })
    }

    @Test
    fun `next and prev walk the screen in steps and stop at the ends`() {
        var s = session(count = 5, step = 2)
        assertFalse(s.hasPrev)
        s = s.next()
        assertEquals(2, s.index)
        s = s.next()
        assertEquals(4, s.index)
        assertEquals(listOf("u4"), s.active.map { it.id })
        assertFalse(s.hasNext)
        assertEquals(s, s.next())
        s = s.prev()
        assertEquals(2, s.index)
        s = s.prev().prev()
        assertEquals(0, s.index)
    }

    @Test
    fun `prev never goes below zero when the step does not divide the index`() {
        val s = session(count = 6, step = 4, index = 2)
        assertEquals(0, s.prev().index)
    }

    @Test
    fun `changing the step size keeps the band position`() {
        val s = session(count = 8, step = 2, index = 4).withLinesPerStep(3)
        assertEquals(4, s.index)
        assertEquals(listOf("u4", "u5", "u6"), s.active.map { it.id })
    }

    @Test
    fun `empty session is safe`() {
        val s = session(count = 0, step = 2)
        assertTrue(s.active.isEmpty())
        assertFalse(s.hasNext)
        assertEquals(uiText(R.string.lens_reading_nothing), s.label)
    }

    @Test
    fun `labels show a range or a single position`() {
        assertEquals(uiText(R.string.lens_reading_range, 1, 2, 5), session(5, 2).label)
        assertEquals(uiText(R.string.lens_reading_position, 5, 5), session(5, 2, index = 4).label)
    }

    @Test
    fun `units are built from blocks with bounds and line counts`() {
        val block = TextBlock(listOf(ScreenLine("a", 10, 20, 110, 60), ScreenLine("b", 10, 66, 90, 106)))
        val u = buildReadingUnits(listOf(block)).single()
        assertEquals(SelRect(10, 20, 110, 106), u.bounds)
        assertEquals(2, u.lineCount)
        assertEquals("a b", u.text)
    }

    @Test
    fun `contrast ratio matches known WCAG values`() {
        assertEquals(21.0, contrastRatio(0xFF000000.toInt(), 0xFFFFFFFF.toInt()), 0.01)
        assertEquals(1.0, contrastRatio(0xFF777777.toInt(), 0xFF777777.toInt()), 0.001)
    }
}
