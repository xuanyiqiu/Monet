package dev.monet.app.feature.lens.capture

import kotlin.math.max
import kotlin.math.min

/**
 * True when the card should sit at the top of the screen for this step: the highlighted text reaches
 * into the strip the bottom card needs ([cardHeight], insets and margin included).
 */
fun cardAtTop(highlightBounds: SelRect, screenHeight: Int, cardHeight: Int): Boolean =
    highlightBounds.bottom > screenHeight - cardHeight

/** Where the card goes and how tall it may get before it scrolls, in pixels. */
data class CardSlot(val atTop: Boolean, val maxHeight: Int)

/** The area the highlight of [boxes] takes, each grown by [around] above and below; null without any. */
fun highlightOf(boxes: List<SelRect>, around: Int): SelRect? = if (boxes.isEmpty()) {
    null
} else {
    SelRect(boxes.minOf { it.left }, boxes.minOf { it.top } - around, boxes.maxOf { it.right }, boxes.maxOf { it.bottom } + around)
}

/**
 * The slot of the card with the word details open: up to [maxHeight] in whichever strip beside the
 * highlight has room (the bottom one first), shrunk to that room so the text is never covered. It
 * depends on the highlight only, not on what the card holds, so content arriving cannot move it.
 *
 * When neither strip has [minHeight] (the highlight fills the screen) covering it cannot be avoided,
 * and the card takes [fallbackHeight], placed as a closed one.
 */
fun openCardSlot(
    highlight: SelRect?,
    screenHeight: Int,
    topInset: Int,
    bottomInset: Int,
    margin: Int,
    maxHeight: Int,
    minHeight: Int,
    fallbackHeight: Int,
    /** Space left between the card and the highlight, when there is room for it. */
    gap: Int = 0,
): CardSlot {
    if (highlight == null) return CardSlot(atTop = false, maxHeight)
    var below = screenHeight - bottomInset - margin - highlight.bottom
    var above = highlight.top - topInset - margin
    if (max(below, above) - gap >= minHeight) {
        below -= gap
        above -= gap
    }
    return when {
        below >= maxHeight -> CardSlot(false, maxHeight)
        above >= maxHeight -> CardSlot(true, maxHeight)
        max(below, above) >= minHeight -> CardSlot(above > below, max(below, above))
        else -> CardSlot(cardAtTop(highlight, screenHeight, fallbackHeight + bottomInset + margin), fallbackHeight)
    }
}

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

/**
 * The tone colours of the word details (the dark theme's; neutral tone uses the muted text). Darker
 * than [CARD_TEXT_COLORS], so with details open the card is more opaque.
 */
val CARD_TONE_COLORS: List<Int> = listOf(0xFFE06A52.toInt(), 0xFFD9A55A.toInt(), 0xFF7DBF8E.toInt(), 0xFF8CA6D8.toInt())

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
