package dev.monet.app.feature.lens.capture

import kotlin.math.max
import kotlin.math.min

/**
 * True when the card should sit at the top of the screen for this step: the highlighted text reaches
 * into the strip the bottom card needs ([cardHeight], insets and margin included).
 */
fun cardAtTop(highlightBounds: SelRect, screenHeight: Int, cardHeight: Int): Boolean =
    highlightBounds.bottom > screenHeight - cardHeight

private const val MIN_CARD_TEXT_CONTRAST = 4.5
private const val ALPHA_STEP = 0.01f

/** Worst case for a see-through card: it sits over a white page. */
private const val WORST_BACKDROP = 0xFFFFFFFF.toInt()

private fun blend(foreground: Int, alpha: Float, backdrop: Int): Int {
    fun mix(shift: Int): Int {
        val f = (foreground shr shift) and 0xFF
        val b = (backdrop shr shift) and 0xFF
        return (f * alpha + b * (1f - alpha)).toInt().coerceIn(0, 255)
    }
    return (0xFF shl 24) or (mix(16) shl 16) or (mix(8) shl 8) or mix(0)
}

/** Every text colour drawn on the card: main text, muted label and progress, retry action. */
val CARD_TEXT_COLORS: List<Int> = listOf(PAPER_LIGHT_THEME, 0xFFDAD5CB.toInt(), 0xFFFFB8A8.toInt())

/** Lowest card opacity at which every colour in [textColors] keeps 4.5:1 over a white page behind the card. */
fun minCardAlpha(surfaceColor: Int, textColors: List<Int> = CARD_TEXT_COLORS): Float {
    var alpha = 0.5f
    while (alpha < 1f && textColors.any { contrastRatio(blend(surfaceColor, alpha, WORST_BACKDROP), it) < MIN_CARD_TEXT_CONTRAST }) {
        alpha += ALPHA_STEP
    }
    return min(alpha, 1f)
}

/** The card's background opacity: what the user asked for, never so low that any of its text stops being readable. */
fun cardAlpha(requested: Float, surfaceColor: Int, textColors: List<Int> = CARD_TEXT_COLORS): Float =
    max(requested, minCardAlpha(surfaceColor, textColors)).coerceAtMost(1f)
