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
    fun `a doubtful read under the open card keeps every unit`() {
        val card = SelRect(36, 1043, 1044, 2243)
        val before = listOf(unit(0, "one", 300), unit(1, "two", 700), unit(2, "three", 1100), unit(3, "four", 1500), unit(4, "five", 2300))
        // Only what is above and below the card was read, and the ids start again.
        val read = listOf(unit(0, "one", 300), unit(1, "two", 700), unit(2, "five", 2300))
        val merged = keepHidden(before, read, listOf(card))
        assertEquals(listOf("one", "two", "three", "four", "five"), merged.map { it.text })
        assertEquals(listOf("u0", "u1", "u2", "u3", "u4"), merged.map { it.id })
    }

    @Test
    fun `a unit partly under a zone replaces what was read of its rest, once`() {
        val whole = unit(0, "first line second line", 1000, bottom = 1100)
        val cut = unit(0, "first line", 1000, bottom = 1040)
        val merged = keepHidden(listOf(whole), listOf(cut), listOf(SelRect(0, 1043, 1080, 2243)))
        assertEquals(listOf("first line second line"), merged.map { it.text })
    }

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
