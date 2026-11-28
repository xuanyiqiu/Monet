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
