package dev.monet.app.feature.lens.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class KeptStepTest {
    private fun unit(i: Int, text: String, top: Int, bottom: Int = top + 100) =
        ReadingUnit("u$i", text, SelRect(40, top, 1000, bottom), 1)

    private val previous = unit(2, "The library opens at nine in the morning.", 765)
    private val page = listOf(
        unit(0, "Opening hours", 300),
        unit(1, "Please read this before you come.", 500),
        previous,
        unit(3, "It closes at eight on weekdays.", 1050),
    )

    @Test
    fun `the same page read again keeps its step`() {
        assertEquals(2, keptStep(previous, page))
    }

    @Test
    fun `a letter read differently and a box a few pixels off change nothing`() {
        val again = page.map { if (it.id == "u2") unit(2, "The 1ibrary opens at nine in the moming.", 771) else it }
        assertEquals(2, keptStep(previous, again))
    }

    @Test
    fun `units grouped differently are found by where they lie`() {
        val merged = listOf(page[0], unit(1, "Please read this before you come. " + previous.text, 500, 865), page[3])
        assertEquals(1, keptStep(previous, merged))
        val split = listOf(page[0], page[1], unit(2, "The library opens", 765, 810), unit(3, "at nine in the morning.", 815, 865))
        assertEquals(2, keptStep(previous, split))
    }

    @Test
    fun `after a scroll nothing is kept`() {
        assertNull(keptStep(previous, page.map { it.copy(bounds = SelRect(40, it.bounds.top - 600, 1000, it.bounds.bottom - 600)) }))
        // Something else now lies where it was.
        assertNull(keptStep(previous, listOf(unit(0, "Tickets cost five euros for adults.", 765))))
        assertNull(keptStep(unit(0, "!!", 765), page))
    }
}
