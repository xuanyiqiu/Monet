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
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.MenuBook
import androidx.compose.material3.IconToggleButton
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.platform.LocalView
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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import dev.monet.app.feature.detail.rubyText
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.sp
import dev.monet.app.core.data.lines.LineExpression
import dev.monet.app.core.data.lines.PackedDetails
import dev.monet.app.core.network.FakeMonetApi
import dev.monet.app.core.network.Lang
import dev.monet.app.core.network.LineAnnotation
import dev.monet.app.core.network.Token
import dev.monet.app.core.settings.PinyinStyle
import dev.monet.app.feature.detail.Breakdown
import dev.monet.app.feature.detail.BreakdownLook
import dev.monet.app.feature.detail.scaled
import dev.monet.app.feature.detail.underlineByToken
import dev.monet.app.feature.detail.underlineStyle
import dev.monet.app.feature.lens.capture.CARD_TONE_COLORS
import dev.monet.app.feature.lens.capture.minCardAlpha
import dev.monet.app.ui.theme.DarkMonetColors
import kotlin.math.max

class ReadingCardActions(
    val onPrevious: () -> Unit,
    val onNext: () -> Unit,
    val onClose: () -> Unit,
    /** Tap on a translation: open the details of that source text. */
    val onOpenDetail: (String) -> Unit,
    val onRetry: () -> Unit,
    val onToggleDetails: () -> Unit = {},
    /** Tap on a word of the breakdown: say it, in its language. */
    val onSpeak: (String, Lang) -> Unit = { _, _ -> },
)

/** The card is dark with light text in both system themes, so it reads over any page. */
internal val CardSurface = Color(INK_LIGHT_THEME)
internal val CardText = Color(PAPER_LIGHT_THEME)
private val CardTextMuted = Color(CARD_TEXT_COLORS[1])
private val CardAccent = Color(CARD_TEXT_COLORS[2])

/** The dark theme's colours, with the card's own text colours, for the word details. */
private val CardColors = DarkMonetColors.copy(
    ink = CardText,
    inkMuted = CardTextMuted,
    // The dark theme's faint ink is unreadable here.
    inkFaint = CardTextMuted,
    tone1 = Color(CARD_TONE_COLORS[0]),
    tone2 = Color(CARD_TONE_COLORS[1]),
    tone3 = Color(CARD_TONE_COLORS[2]),
    tone4 = Color(CARD_TONE_COLORS[3]),
    tone5 = CardTextMuted,
)

/** The opacity that keeps the tone colours readable over a white page. */
internal val CARD_DETAILS_MIN_ALPHA = minCardAlpha(INK_LIGHT_THEME, CARD_TEXT_COLORS + CARD_TONE_COLORS)

/** The width a meaning gets under its word, at text scale 1 and font scale 1. */
private val GLOSS_WIDTH = 64.sp

private const val REVEAL_MS = 180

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
    /** The card's window is held by its bottom edge, so that is where the content must stay. */
    anchorBottom: Boolean = false,
) {
    val t = Monet.type
    val session = state.session
    val shape = RoundedCornerShape(Radius.md)
    // A new step starts at the top of its text, not where the previous one was scrolled to.
    // Lazy, so a long step with details open only draws the lines in sight.
    val list = remember(session.index, session.linesPerStep) { LazyListState() }
    // The window takes its new size at once; only what appears inside it moves. Zero scale
    // ("remove animations") finishes this at once.
    val still = LocalInspectionMode.current
    val reveal = remember(state.detailsOpen) { Animatable(if (still) 1f else 0f) }
    LaunchedEffect(reveal) { if (state.detailsOpen) reveal.animateTo(1f, tween(REVEAL_MS)) }
    val view = LocalView.current
    val alpha = if (state.detailsOpen) max(state.cardAlpha, CARD_DETAILS_MIN_ALPHA) else state.cardAlpha
    Column(
        modifier
            .fillMaxWidth()
            // Compose may draw a new size one frame before the window has it. Held by the window's
            // own edge, that frame still shows the bottom row where it belongs.
            .drawWithContent {
                val gap = if (anchorBottom && view.height > 0) view.height - size.height else 0f
                translate(top = gap) { this@drawWithContent.drawContent() }
            }
            .shadow(2.dp, shape)
            .background(CardSurface.copy(alpha = alpha), shape)
            .onSizeChanged { onHeight(it.height) }
            .heightIn(max = maxHeight)
            .padding(start = Spacing.x4, end = Spacing.x2, top = Spacing.x3, bottom = Spacing.x1),
    ) {
        LazyColumn(
            Modifier
                .weight(1f, fill = false)
                .padding(end = Spacing.x2),
            state = list,
            verticalArrangement = Arrangement.spacedBy(if (state.detailsOpen) Spacing.x4 else Spacing.x2),
        ) {
            if (session.active.isEmpty()) {
                item {
                    Text(stringResource(R.string.lens_card_nothing_more), style = t.body.scaled(state.textScale), color = CardTextMuted)
                }
            }
            items(session.active, key = { it.id }) { unit ->
                val text = state.translations[unit.id] ?: ChipText.Loading
                Column(verticalArrangement = Arrangement.spacedBy(Spacing.x2)) {
                    CardLine(unit, text, state.textScale, actions)
                    if (state.detailsOpen && text is ChipText.Text) {
                        val appear = Modifier.graphicsLayer {
                            this.alpha = reveal.value
                            translationY = (1f - reveal.value) * Spacing.x2.toPx()
                        }
                        CardDetails(text, state.pinyinStyle, state.textScale, actions.onSpeak, appear)
                    }
                }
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
            DetailsToggle(state.detailsOpen, actions.onToggleDetails)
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

/** Each word with its reading and meaning, then the line's expressions. */
@Composable
private fun CardDetails(
    line: ChipText.Text,
    style: PinyinStyle,
    scale: Float,
    onSpeak: (String, Lang) -> Unit,
    modifier: Modifier = Modifier,
) {
    val packed = line.details ?: return
    // Unpacked once per line shown, not on every update of the card.
    val details = remember(packed) { packed.unpack() } ?: return
    val underline = remember(details) {
        underlineByToken(details.tokens.size, details.expressions.map { Triple(it.tokenStart, it.tokenEnd, it.kind) })
    }
    val density = LocalDensity.current
    val glossWidth = with(density) { GLOSS_WIDTH.toDp() }
    val hasReadings = remember(details, style) { details.tokens.any { rubyText(it, details.lang, style, CardColors).isNotEmpty() } }
    // Decided when the line is first drawn and kept, so nothing moves afterwards: two rows while the
    // meanings are awaited, else one when they all fit in it.
    val measurer = rememberTextMeasurer()
    val glossStyle = Monet.type.ruby.scaled(scale)
    val glossRows = rememberSaveable(line.value, scale) {
        val width = Constraints(maxWidth = with(density) { (glossWidth * scale).roundToPx() })
        val fits = details.tokens.all { token ->
            val gloss = token.gloss
            gloss == null || measurer.measure(gloss, glossStyle, constraints = width).lineCount <= 1
        }
        if (line.awaitingGlosses || !fits) 2 else 1
    }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(Spacing.x2)) {
        // A line already in the target language has nothing to say under its words.
        if (showsWords(hasReadings, details.tokens, line.awaitingGlosses)) Breakdown(
            details.tokens,
            details.lang,
            style,
            underline,
            onSpeakToken = { onSpeak(it, details.lang) },
            look = BreakdownLook(
                CardColors,
                scale,
                glossWidth,
                showGlosses = showsGlosses(packed, line.awaitingGlosses),
                showReadings = hasReadings,
                glossRows = glossRows,
            ),
        )
        details.expressions.forEach { ExpressionRow(it, scale, line.awaitingGlosses) }
    }
}

/** The breakdown says something: there are readings, or meanings, or meanings still to come. */
internal fun showsWords(hasReadings: Boolean, tokens: List<Token>, awaiting: Boolean): Boolean =
    hasReadings || awaiting || tokens.any { it.gloss != null }

/** Room for meanings is kept while they may come, and given up when they will not. */
internal fun showsGlosses(details: PackedDetails, awaiting: Boolean): Boolean = details.glossed || awaiting

/**
 * What to say after the expression: the explanation in the user's language, else the dictionary's.
 * While one may still come, neither: the dictionary's could be in another language and then be
 * swapped under the user's eyes.
 */
internal fun expressionText(expression: LineExpression, awaiting: Boolean): String? =
    expression.explanation ?: expression.meaning.takeUnless { awaiting }

@Composable
private fun ExpressionRow(expression: LineExpression, scale: Float, awaiting: Boolean) {
    val t = Monet.type
    val accent = if (expression.kind.underlineStyle() == UnderlineStyle.INDIGO_DOTTED) CardColors.indigo else CardColors.seal
    Text(
        buildAnnotatedString {
            withStyle(SpanStyle(color = accent, fontWeight = FontWeight.SemiBold)) { append(expression.text) }
            expressionText(expression, awaiting)?.let {
                append("  ")
                append(it)
            }
        },
        style = t.body.scaled(scale),
        color = CardText,
    )
}

@Composable
private fun DetailsToggle(open: Boolean, onToggle: () -> Unit) {
    IconToggleButton(
        checked = open,
        onCheckedChange = { onToggle() },
        modifier = Modifier
            .size(44.dp)
            .background(if (open) CardAccent.copy(alpha = 0.18f) else Color.Transparent, CircleShape),
    ) {
        Icon(
            Icons.AutoMirrored.Outlined.MenuBook,
            contentDescription = stringResource(R.string.lens_card_word_details),
            tint = if (open) CardAccent else CardText,
        )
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

private fun previewDetails(open: Boolean): ReadingUiState {
    val sample = FakeMonetApi.Samples.chengyu
    val line = LineAnnotation(sample.id, sample.text, sample.sourceLang, sample.translation, sample.tokens, sample.expressions)
    return previewState(ChipText.Text(sample.translation, UnderlineStyle.INDIGO_DOTTED, PackedDetails.of(line))).copy(detailsOpen = open)
}

@Preview(name = "Reading card details closed", widthDp = 360)
@Composable
private fun ReadingCardClosedPreview() {
    MonetTheme(darkTheme = false) { ReadingCard(previewDetails(open = false), previewActions, 420.dp, Modifier.padding(Spacing.x2)) }
}

@Preview(name = "Reading card details open", widthDp = 360)
@Composable
private fun ReadingCardOpenPreview() {
    MonetTheme(darkTheme = false) { ReadingCard(previewDetails(open = true), previewActions, 420.dp, Modifier.padding(Spacing.x2)) }
}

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
