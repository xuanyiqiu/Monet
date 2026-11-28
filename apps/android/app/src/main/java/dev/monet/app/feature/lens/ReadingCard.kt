package dev.monet.app.feature.lens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.monet.app.feature.detail.UnderlineStyle
import dev.monet.app.feature.lens.capture.INK_LIGHT_THEME
import dev.monet.app.feature.lens.capture.CARD_TEXT_COLORS
import dev.monet.app.feature.lens.capture.PAPER_LIGHT_THEME
import dev.monet.app.feature.lens.capture.ReadingSession
import dev.monet.app.feature.lens.capture.ReadingUnit
import dev.monet.app.feature.lens.capture.SelRect
import dev.monet.app.ui.theme.Monet
import dev.monet.app.ui.theme.MonetTheme
import dev.monet.app.ui.theme.Radius
import dev.monet.app.ui.theme.Spacing
import androidx.compose.ui.res.stringResource
import dev.monet.app.R
import dev.monet.app.core.ui.asString
import dev.monet.app.core.ui.uiText

class ReadingCardActions(
    val onPrevious: () -> Unit,
    val onNext: () -> Unit,
    val onClose: () -> Unit,
    /** Tap on a translation: open the details of that source text. */
    val onOpenDetail: (String) -> Unit,
    val onRetry: () -> Unit,
)

/** The card is dark with light text in both system themes, so it reads over any page. */
internal val CardSurface = Color(INK_LIGHT_THEME)
internal val CardText = Color(PAPER_LIGHT_THEME)
private val CardTextMuted = Color(CARD_TEXT_COLORS[1])
private val CardAccent = Color(CARD_TEXT_COLORS[2])

private fun TextStyle.scaled(scale: Float): TextStyle = copy(
    fontSize = fontSize * scale,
    lineHeight = if (lineHeight.isSpecified) lineHeight * scale else lineHeight,
)

private val androidx.compose.ui.unit.TextUnit.isSpecified: Boolean
    get() = this != androidx.compose.ui.unit.TextUnit.Unspecified

/**
 * A short, clean card for the active units: their translations, the progress and previous / next /
 * close. Tapping a translation opens its details. It scrolls past [maxHeight], which also keeps it
 * usable at large font scales.
 */
@Composable
fun ReadingCard(
    state: ReadingUiState,
    actions: ReadingCardActions,
    maxHeight: Dp,
    modifier: Modifier = Modifier,
    onHeight: (Int) -> Unit = {},
) {
    val t = Monet.type
    val session = state.session
    val shape = RoundedCornerShape(Radius.md)
    // A new step starts at the top of its text, not where the previous one was scrolled to.
    val scroll = remember(session.index, session.linesPerStep) { ScrollState(0) }
    Column(
        modifier
            .fillMaxWidth()
            .onSizeChanged { onHeight(it.height) }
            .shadow(2.dp, shape)
            .background(CardSurface.copy(alpha = state.cardAlpha), shape)
            .heightIn(max = maxHeight)
            .padding(start = Spacing.x4, end = Spacing.x2, top = Spacing.x3, bottom = Spacing.x1),
    ) {
        Column(
            Modifier
                .weight(1f, fill = false)
                .verticalScroll(scroll)
                .padding(end = Spacing.x2),
            verticalArrangement = Arrangement.spacedBy(Spacing.x2),
        ) {
            if (session.active.isEmpty()) {
                Text(stringResource(R.string.lens_card_nothing_more), style = t.body.scaled(state.textScale), color = CardTextMuted)
            }
            session.active.forEach { unit ->
                CardLine(unit, state.translations[unit.id] ?: ChipText.Loading, state.textScale, actions)
            }
        }
        val progressLabel = session.label.asString()
        val progressDescription = stringResource(R.string.lens_card_progress, progressLabel)
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                progressLabel,
                style = t.label,
                color = CardTextMuted,
                modifier = Modifier.weight(1f).semantics { contentDescription = progressDescription },
            )
            CardIcon(Icons.Outlined.KeyboardArrowUp, stringResource(R.string.lens_card_previous), enabled = session.hasPrev, onClick = actions.onPrevious)
            CardIcon(Icons.Outlined.KeyboardArrowDown, stringResource(R.string.lens_card_next), enabled = session.hasNext, onClick = actions.onNext)
            CardIcon(Icons.Outlined.Close, stringResource(R.string.lens_card_stop), enabled = true, onClick = actions.onClose)
        }
    }
}

@Composable
private fun CardLine(unit: ReadingUnit, text: ChipText, scale: Float, actions: ReadingCardActions) {
    val t = Monet.type
    when (text) {
        ChipText.Loading -> Text(stringResource(R.string.common_translating), style = t.body.scaled(scale), color = CardTextMuted)
        is ChipText.Unavailable -> Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text.note?.asString() ?: stringResource(R.string.lens_card_unavailable),
                style = t.body.scaled(scale),
                color = CardText,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = actions.onRetry) { Text(stringResource(R.string.common_try_again), style = t.label, color = CardAccent) }
        }
        is ChipText.Text -> {
            val description = stringResource(
                if (text.hint != null) R.string.lens_card_translation_expr else R.string.lens_card_translation,
                text.value,
            )
            Text(
            text.value,
            style = t.reading.scaled(scale),
            color = CardText,
            textDecoration = if (text.hint != null) TextDecoration.Underline else null,
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClickLabel = stringResource(R.string.lens_card_open_details)) { actions.onOpenDetail(unit.text) }
                .semantics { contentDescription = description },
            )
        }
    }
}

@Composable
private fun CardIcon(icon: ImageVector, description: String, enabled: Boolean, onClick: () -> Unit) {
    IconButton(onClick = onClick, enabled = enabled, modifier = Modifier.size(44.dp)) {
        Icon(icon, contentDescription = description, tint = if (enabled) CardText else CardText.copy(alpha = 0.35f))
    }
}

// ---- Previews ---------------------------------------------------------------------------------

private fun previewState(translation: ChipText) = ReadingUiState(
    session = ReadingSession(
        units = listOf(
            ReadingUnit("u0", "他这样做简直是画蛇添足。", SelRect(40, 200, 600, 260), 1),
            ReadingUnit("u1", "你好", SelRect(40, 300, 300, 340), 1),
        ),
        linesPerStep = 1,
    ),
    translations = mapOf("u0" to translation),
)

private val previewActions = ReadingCardActions({}, {}, {}, {}, {})

@Preview(name = "Reading card light", showBackground = true, widthDp = 360, backgroundColor = 0xFFFFFFFF)
@Composable
private fun ReadingCardLightPreview() {
    MonetTheme(darkTheme = false) {
        ReadingCard(
            previewState(ChipText.Text("He ruined it by overdoing it.", UnderlineStyle.SEAL_WAVY)),
            previewActions, 240.dp, Modifier.padding(Spacing.x2),
        )
    }
}

@Preview(name = "Reading card dark", showBackground = true, widthDp = 360, backgroundColor = 0xFF151412)
@Composable
private fun ReadingCardDarkPreview() {
    MonetTheme(darkTheme = true) {
        ReadingCard(previewState(ChipText.Unavailable(uiText(R.string.common_unreachable))), previewActions, 240.dp, Modifier.padding(Spacing.x2))
    }
}

@Preview(name = "Reading card loading 200%", showBackground = true, widthDp = 360, fontScale = 2f)
@Composable
private fun ReadingCardLoadingPreview() {
    MonetTheme(darkTheme = false) {
        ReadingCard(previewState(ChipText.Loading), previewActions, 240.dp, Modifier.padding(Spacing.x2))
    }
}
