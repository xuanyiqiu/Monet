package dev.monet.app.feature.lens.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CardPlacementTest {
    private val screen = 2400

    @Test
    fun `highlight in the bottom area moves the card to the top`() {
        assertTrue(cardAtTop(SelRect(40, 2000, 900, 2100), screen, cardHeight = 500))
    }

    @Test
    fun `highlight near the top keeps the card at the bottom`() {
        assertFalse(cardAtTop(SelRect(40, 300, 900, 400), screen, cardHeight = 500))
    }

    @Test
    fun `a tall card needs a bigger free strip`() {
        val highlight = SelRect(40, 1200, 900, 1300)
        assertFalse(cardAtTop(highlight, screen, cardHeight = 500))
        assertTrue(cardAtTop(highlight, screen, cardHeight = 1200))
    }

    @Test
    fun `a highlight ending exactly where the card starts is not covered`() {
        assertFalse(cardAtTop(SelRect(0, 1800, 100, 1900), screen, cardHeight = 500))
    }

    private fun slot(highlight: SelRect?) = openCardSlot(
        highlight, screen, topInset = 80, bottomInset = 100, margin = 20,
        maxHeight = 1_200, minHeight = 480, fallbackHeight = 840,
    )

    @Test
    fun `the open card takes the strip with room and never covers the highlight`() {
        assertEquals(CardSlot(false, 1_200), slot(null))
        assertEquals(CardSlot(false, 1_200), slot(SelRect(0, 300, 900, 400)))
        assertEquals(CardSlot(true, 1_200), slot(SelRect(0, 1_800, 900, 1_900)))
        // Neither strip holds all of it: the roomier one, shrunk to fit.
        assertEquals(CardSlot(false, 2_400 - 100 - 20 - 1_300), slot(SelRect(0, 900, 900, 1_300)))
        assertEquals(CardSlot(true, 1_300 - 80 - 20), slot(SelRect(0, 1_300, 900, 1_600)))
    }

    @Test
    fun `a highlight that fills the screen leaves the card its closed height`() {
        assertEquals(CardSlot(true, 840), slot(SelRect(0, 200, 900, 2_200)))
    }

    @Test
    fun `tone colours are readable on the card with details open`() {
        val alpha = cardAlpha(0.70f, INK_LIGHT_THEME, CARD_TEXT_COLORS + CARD_TONE_COLORS)
        val onWhite = blendOnWhite(INK_LIGHT_THEME, alpha)
        (CARD_TEXT_COLORS + CARD_TONE_COLORS).forEach { color ->
            assertTrue("contrast for ${Integer.toHexString(color)}", contrastRatio(onWhite, color) >= 4.5)
        }
        assertTrue(alpha < 1f)
    }

    /** A 1080x2400 phone at density 2.625: navigation bar 126 px, margin 31, highlight reach 15. */
    private fun phoneSlot(vararg boxes: SelRect) = openCardSlot(
        highlightOf(boxes.toList(), around = 15), 2400, topInset = 63, bottomInset = 126, margin = 31,
        maxHeight = 1200, minHeight = 472, fallbackHeight = 840,
    )

    @Test
    fun `the open card stops short of the lowest active unit, and is placed anew when the units change`() {
        val third = SelRect(40, 765, 1000, 913)
        val fourth = SelRect(40, 1051, 1000, 1123)
        assertEquals(CardSlot(false, 1200), phoneSlot(third))
        val slot = phoneSlot(third, fourth)
        assertEquals(CardSlot(false, 1105), slot)
        val cardTop = 2400 - 126 - 31 - slot.maxHeight
        assertTrue(cardTop >= fourth.bottom + 15)
    }

    @Test
    fun `the open card leaves a gap to the highlight when there is room for one`() {
        fun gapped(highlight: SelRect) = openCardSlot(
            highlight, 2400, topInset = 63, bottomInset = 126, margin = 31,
            maxHeight = 1200, minHeight = 472, fallbackHeight = 840, gap = 21,
        )
        assertEquals(CardSlot(false, 1105 - 21), gapped(SelRect(40, 750, 1000, 1138)))
        // Room for the smallest card but not for the gap too: the room is used as it is.
        assertEquals(CardSlot(false, 480), gapped(SelRect(0, 100, 900, 1763)))
    }

    @Test
    fun `card opacity never drops below what keeps the text readable`() {
        val floor = minCardAlpha(INK_LIGHT_THEME)
        assertTrue(floor in 0.5f..0.9f)
        assertEquals(floor, cardAlpha(0.1f, INK_LIGHT_THEME), 0.0001f)
        assertEquals(0.9f, cardAlpha(0.9f, INK_LIGHT_THEME), 0.0001f)
    }

    @Test
    fun `every card text colour stays readable at the lowest opacity setting`() {
        // The 40% setting asks for 0.70 (see readScrimAlpha + 0.05); the floor may raise it.
        val alpha = cardAlpha(0.70f, INK_LIGHT_THEME)
        val onWhite = blendOnWhite(INK_LIGHT_THEME, alpha)
        CARD_TEXT_COLORS.forEach { color ->
            assertTrue("contrast for ${Integer.toHexString(color)}", contrastRatio(onWhite, color) >= 4.5)
        }
    }

    private fun blendOnWhite(fg: Int, alpha: Float): Int {
        fun mix(shift: Int) = (((fg shr shift) and 0xFF) * alpha + 255 * (1 - alpha)).toInt().coerceIn(0, 255)
        return (0xFF shl 24) or (mix(16) shl 16) or (mix(8) shl 8) or mix(0)
    }
}
