package dev.monet.app.feature.lens

import dev.monet.app.core.data.lines.PackedDetails
import dev.monet.app.core.settings.PinyinStyle
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import dev.monet.app.feature.detail.UnderlineStyle
import dev.monet.app.feature.lens.capture.ReadingSession
import dev.monet.app.ui.theme.Monet
import dev.monet.app.core.ui.UiText

sealed interface ChipText {
    data object Loading : ChipText

    /** @param hint set when the line holds an idiom, meme or wordplay worth opening the details for. */
    data class Text(
        val value: String,
        val hint: UnderlineStyle? = null,
        /** The word-by-word breakdown, unpacked only when the card shows it. */
        val details: PackedDetails? = null,
        /** The meanings are still on their way: the card keeps room for them. */
        val awaitingGlosses: Boolean = false,
    ) : ChipText

    data class Unavailable(val note: UiText?) : ChipText
}

data class ReadingUiState(
    val session: ReadingSession,
    /** Translation per active unit id. */
    val translations: Map<String, ChipText>,
    /** Opacity of the card's background, already kept readable (see `cardAlpha`). */
    val cardAlpha: Float = 0.9f,
    /** The user's text size preference for the card. */
    val textScale: Float = 1f,
    /** The card shows each word's reading and meaning under the translation. */
    val detailsOpen: Boolean = false,
    val pinyinStyle: PinyinStyle = PinyinStyle.TONE_COLORS,
)

/** The original text stays readable under the highlight: a few pixels of room around the OCR box. */
internal val HIGHLIGHT_INFLATE = 4.dp
private const val HIGHLIGHT_FILL_ALPHA = 0.28f
private const val HIGHLIGHT_RULE_ALPHA = 0.7f

/**
 * The one non-touchable layer drawn over the other app: a translucent seal highlight on the active
 * units. Nothing is covered or dimmed, and already-read text is left alone. Taps pass through.
 */
@Composable
fun ReadingBand(state: ReadingUiState) {
    val seal = Monet.colors.seal
    Box(Modifier.fillMaxSize()) {
        Canvas(Modifier.fillMaxSize()) {
            val inflate = HIGHLIGHT_INFLATE.toPx()
            val radius = CornerRadius(6.dp.toPx())
            state.session.active.forEach { unit ->
                val b = unit.bounds
                val topLeft = Offset(b.left - inflate, b.top - inflate)
                val box = Size(b.width + 2 * inflate, b.height + 2 * inflate)
                drawRoundRect(seal.copy(alpha = HIGHLIGHT_FILL_ALPHA), topLeft, box, radius)
                drawRoundRect(seal.copy(alpha = HIGHLIGHT_RULE_ALPHA), topLeft, box, radius, style = Stroke(1.dp.toPx()))
            }
        }
    }
}
