package dev.monet.app.feature.detail

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.VolumeUp
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.outlined.BookmarkBorder
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Flag
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.SlowMotionVideo
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.isSpecified
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.foundation.layout.heightIn
import androidx.compose.ui.unit.dp
import dev.monet.app.core.network.Annotation
import dev.monet.app.core.network.Expression
import dev.monet.app.core.network.ExpressionKind
import dev.monet.app.core.network.ExpressionSource
import dev.monet.app.core.network.FakeMonetApi
import dev.monet.app.core.network.Lang
import dev.monet.app.core.network.Token
import dev.monet.app.core.network.TokenKind
import dev.monet.app.core.settings.PinyinStyle
import dev.monet.app.ui.theme.Monet
import dev.monet.app.ui.theme.MonetColors
import dev.monet.app.ui.theme.MonetTheme
import dev.monet.app.ui.theme.Radius
import dev.monet.app.ui.theme.Spacing
import androidx.compose.ui.res.stringResource
import dev.monet.app.R
import dev.monet.app.core.ui.asString

class DetailActions(
    val onRetry: () -> Unit,
    val onSpeak: (slow: Boolean) -> Unit,
    val onCopy: () -> Unit,
    val onShare: () -> Unit,
    val onSpeakToken: (String) -> Unit = {},
    val onSave: () -> Unit = {},
    val onReport: () -> Unit = {},
    val saved: Boolean = false,
    val report: ReportState = ReportState.Idle,
)

@Composable
fun DetailContent(state: DetailUiState, actions: DetailActions, modifier: Modifier = Modifier) {
    Column(
        modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .navigationBarsPadding()
            .padding(horizontal = Spacing.gutter, vertical = Spacing.x4),
        verticalArrangement = Arrangement.spacedBy(Spacing.x6),
    ) {
        when (state) {
            DetailUiState.Loading -> DetailSkeleton()
            is DetailUiState.Failed -> FailedBlock(state, actions.onRetry)
            is DetailUiState.Ready -> ReadyBlock(state, actions)
        }
    }
}

@Composable
private fun ReadyBlock(state: DetailUiState.Ready, actions: DetailActions) {
    val a = state.annotation
    Section(stringResource(R.string.detail_section_meaning)) {
        if (state.translationMissing) {
            Text(stringResource(R.string.detail_translation_busy), style = Monet.type.body, color = Monet.colors.inkMuted)
            a.note?.let { Text(it, style = Monet.type.body, color = Monet.colors.inkMuted) }
            TextButton(onClick = actions.onRetry) {
                Text(stringResource(R.string.common_try_again), style = Monet.type.label, color = Monet.colors.seal)
            }
        } else {
            Text(a.translation, style = Monet.type.reading, color = Monet.colors.ink)
            a.note?.let { Text(it, style = Monet.type.body, color = Monet.colors.inkMuted) }
        }
        ActionRow(actions, canReport = !state.translationMissing)
    }
    HorizontalDivider(color = Monet.colors.hairline)
    Section(stringResource(R.string.detail_section_breakdown)) { Breakdown(a, state.pinyinStyle, actions.onSpeakToken) }
    if (a.expressions.isNotEmpty()) {
        HorizontalDivider(color = Monet.colors.hairline)
        Section(stringResource(R.string.detail_section_why)) {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.x3)) {
                a.expressions.forEach { ExpressionCard(it) }
            }
        }
    }
}

@Composable
private fun Section(title: String, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.x3)) {
        Text(title, style = Monet.type.label, color = Monet.colors.inkMuted)
        content()
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ActionRow(actions: DetailActions, canReport: Boolean) {
    val c = Monet.colors
    FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.x1)) {
        ActionButton(stringResource(R.string.detail_listen), Icons.AutoMirrored.Outlined.VolumeUp, c.seal, description = stringResource(R.string.detail_listen_desc)) { actions.onSpeak(false) }
        ActionButton(stringResource(R.string.detail_slow), Icons.Outlined.SlowMotionVideo, c.ink) { actions.onSpeak(true) }
        ActionButton(stringResource(R.string.detail_copy), Icons.Outlined.ContentCopy, c.ink, onClick = actions.onCopy)
        ActionButton(stringResource(R.string.detail_share), Icons.Outlined.Share, c.ink, onClick = actions.onShare)
        ActionButton(
            stringResource(if (actions.saved) R.string.detail_saved else R.string.detail_save),
            if (actions.saved) Icons.Filled.Bookmark else Icons.Outlined.BookmarkBorder,
            if (actions.saved) c.seal else c.ink,
            enabled = !actions.saved,
            description = stringResource(if (actions.saved) R.string.detail_saved_desc else R.string.detail_save_desc),
            onClick = actions.onSave,
        )
        if (canReport) {
            val sent = actions.report == ReportState.Sent
            val sending = actions.report == ReportState.Sending
            ActionButton(
                stringResource(if (sent) R.string.detail_reported else if (sending) R.string.detail_sending else R.string.detail_report),
                Icons.Outlined.Flag,
                c.ink,
                enabled = !sent && !sending,
                description = stringResource(if (sent) R.string.detail_reported_desc else R.string.detail_report_desc),
                onClick = actions.onReport,
            )
        }
    }
    when (val r = actions.report) {
        ReportState.Sent -> Text(stringResource(R.string.detail_report_thanks), style = Monet.type.label, color = c.inkMuted)
        is ReportState.Failed -> Text(r.message.asString(), style = Monet.type.body, color = c.ink)
        else -> Unit
    }
}

@Composable
private fun ActionButton(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    tint: Color,
    enabled: Boolean = true,
    description: String = label,
    onClick: () -> Unit,
) {
    TextButton(onClick = onClick, enabled = enabled, modifier = Modifier.heightIn(min = 48.dp).semantics { contentDescription = description }) {
        Icon(icon, contentDescription = null, tint = tint)
        Text(label, style = Monet.type.label, color = tint, modifier = Modifier.padding(start = Spacing.x1))
    }
}

// ---- Breakdown -----------------------------------------------------------------------------

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Breakdown(a: Annotation, style: PinyinStyle, onSpeakToken: (String) -> Unit) {
    val underline = remember(a) {
        underlineByToken(a.tokens.size, a.expressions.map { Triple(it.tokenStart, it.tokenEnd, it.kind) })
    }
    Breakdown(a.tokens, a.sourceLang, style, underline, onSpeakToken)
}

/**
 * How [Breakdown] draws outside the detail sheet: its own [colors] and text [scale]. With a
 * [glossWidth] each meaning gets a box of that width and two rows, so a meaning that arrives later
 * moves nothing; [showGlosses] false leaves the box out.
 */
internal class BreakdownLook(
    val colors: MonetColors,
    val scale: Float = 1f,
    val glossWidth: Dp? = null,
    val showGlosses: Boolean = true,
    /** False when no word of the line has a reading: no row is kept for it. */
    val showReadings: Boolean = true,
    /** How many rows the [glossWidth] box has. */
    val glossRows: Int = 2,
)

/** The words of a text as a flow of cells: reading on top, the word, its meaning below. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun Breakdown(
    tokens: List<Token>,
    lang: Lang,
    style: PinyinStyle,
    underline: Map<Int, UnderlineStyle>,
    onSpeakToken: (String) -> Unit,
    modifier: Modifier = Modifier,
    look: BreakdownLook = BreakdownLook(Monet.colors),
) {
    FlowRow(
        modifier,
        horizontalArrangement = Arrangement.spacedBy(Spacing.x1),
        verticalArrangement = Arrangement.spacedBy(Spacing.x3),
    ) {
        tokens.forEachIndexed { i, token ->
            if (token.kind == TokenKind.SPACE) {
                Box(Modifier.width(Spacing.x2))
            } else {
                TokenCell(token, lang, style, underline[i], onSpeakToken, look)
            }
        }
    }
}

/** Which tokens to underline, from each expression's first token, end token and kind. */
internal fun underlineByToken(tokenCount: Int, expressions: List<Triple<Int, Int, ExpressionKind>>): Map<Int, UnderlineStyle> = buildMap {
    expressions.forEach { (start, end, kind) ->
        for (i in start.coerceAtLeast(0) until minOf(end, tokenCount)) put(i, kind.underlineStyle())
    }
}

@Composable
private fun TokenCell(
    token: Token,
    lang: Lang,
    style: PinyinStyle,
    underline: UnderlineStyle?,
    onSpeak: (String) -> Unit,
    look: BreakdownLook,
) {
    val c = look.colors
    val t = Monet.type
    val ruby = rubyText(token, lang, style, c)
    val description = listOfNotNull(token.text, token.pinyin ?: token.ipa, token.gloss).joinToString(", ")
    val speakable = token.kind != TokenKind.PUNCT
    val speakableDescription = stringResource(R.string.detail_token_speakable, description)
    Column(
        Modifier
            .semantics(mergeDescendants = true) { contentDescription = if (speakable) speakableDescription else description }
            .clickable(enabled = speakable) { onSpeak(token.text) }
            .padding(horizontal = Spacing.x1),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (look.showReadings) {
            Text(ruby, style = (if (lang == Lang.ZH) t.ruby else t.ipa).scaled(look.scale), textAlign = TextAlign.Center, color = c.inkMuted)
        }
        Text(
            token.text,
            style = (if (lang == Lang.ZH) t.hanzi.copy(fontSize = t.reading.fontSize * 1.2f) else t.reading).scaled(look.scale),
            color = if (token.kind == TokenKind.PUNCT) c.inkFaint else c.ink,
            modifier = Modifier.expressionUnderline(underline, c),
        )
        val glossWidth = look.glossWidth
        if (glossWidth == null) {
            Text(
                token.gloss.orEmpty(),
                style = t.ruby,
                textAlign = TextAlign.Center,
                color = c.inkFaint,
                modifier = Modifier.widthIn(max = 96.dp),
            )
        } else if (look.showGlosses && token.kind != TokenKind.PUNCT) {
            // Fades in when it arrives; one that is there from the start just shows.
            val shown by animateFloatAsState(if (token.gloss == null) 0f else 1f, tween(200), label = "gloss")
            Text(
                token.gloss.orEmpty(),
                style = t.ruby.scaled(look.scale),
                textAlign = TextAlign.Center,
                color = c.inkFaint,
                minLines = look.glossRows,
                maxLines = look.glossRows,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.width(glossWidth * look.scale).alpha(shown),
            )
        }
    }
}

internal fun rubyText(token: Token, lang: Lang, style: PinyinStyle, c: MonetColors): AnnotatedString {
    if (lang != Lang.ZH) return AnnotatedString(token.ipa.orEmpty())
    if (style == PinyinStyle.OFF) return AnnotatedString("")
    if (style == PinyinStyle.NUMBERED) return AnnotatedString(token.pinyinNumbered ?: token.pinyin.orEmpty())
    val syllables = splitSyllables(token.pinyin, token.pinyinNumbered)
    return buildAnnotatedString {
        syllables.forEachIndexed { i, s ->
            if (i > 0) append(" ")
            val color = if (style == PinyinStyle.TONE_COLORS) toneColor(s.tone, c) else Color.Unspecified
            withStyle(SpanStyle(color = color)) { append(s.text) }
        }
    }
}

internal fun toneColor(tone: Int, c: MonetColors): Color = when (tone) {
    1 -> c.tone1
    2 -> c.tone2
    3 -> c.tone3
    4 -> c.tone4
    else -> c.tone5
}

private fun Modifier.expressionUnderline(style: UnderlineStyle?, c: MonetColors): Modifier {
    if (style == null) return this
    return drawBehind {
        val stroke = 1.5.dp.toPx()
        val y = size.height - stroke
        when (style) {
            UnderlineStyle.INDIGO_DOTTED -> drawLine(
                color = c.indigo,
                start = Offset(0f, y),
                end = Offset(size.width, y),
                strokeWidth = stroke,
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(stroke, stroke * 1.5f)),
            )
            UnderlineStyle.SEAL_WAVY -> {
                val step = 4.dp.toPx()
                val amp = 1.5.dp.toPx()
                val path = Path().apply {
                    moveTo(0f, y)
                    var x = 0f
                    var up = true
                    while (x < size.width) {
                        quadraticTo(x + step / 2, if (up) y - amp else y + amp, x + step, y)
                        x += step
                        up = !up
                    }
                }
                drawPath(path, c.seal, style = Stroke(width = stroke / 1.5f))
            }
        }
    }
}

internal fun TextStyle.scaled(scale: Float): TextStyle = if (scale == 1f) {
    this
} else {
    copy(fontSize = fontSize * scale, lineHeight = if (lineHeight.isSpecified) lineHeight * scale else lineHeight)
}

// ---- Expression card -----------------------------------------------------------------------

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ExpressionCard(e: Expression) {
    val c = Monet.colors
    val t = Monet.type
    val accent = if (e.kind.underlineStyle() == UnderlineStyle.INDIGO_DOTTED) c.indigo else c.seal
    Surface(
        color = c.surface,
        shape = RoundedCornerShape(Radius.md),
        border = BorderStroke(1.dp, c.hairline),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(Spacing.x4), verticalArrangement = Arrangement.spacedBy(Spacing.x2)) {
            FlowRow(
                verticalArrangement = Arrangement.spacedBy(Spacing.x1),
                horizontalArrangement = Arrangement.spacedBy(Spacing.x2),
            ) {
                Surface(
                    color = Color.Transparent,
                    shape = RoundedCornerShape(Radius.xs),
                    border = BorderStroke(1.dp, accent),
                ) {
                    Text(
                        e.kind.label(),
                        style = t.label,
                        color = accent,
                        modifier = Modifier.padding(horizontal = Spacing.x2, vertical = 2.dp),
                    )
                }
                Text(e.text, style = t.title, color = c.ink)
                e.pinyin?.let { Text(it, style = t.ruby, color = c.inkMuted) }
            }
            val literal = e.literal
            Text(
                if (literal != null) stringResource(R.string.detail_literal_meaning, literal, e.meaning) else e.meaning,
                style = t.reading,
                color = c.ink,
            )
            DefinitionRow(stringResource(R.string.detail_origin), e.origin)
            DefinitionRow(stringResource(R.string.detail_tone), e.register)
            DefinitionRow(stringResource(R.string.detail_equivalent), e.equivalent)
            Text(
                stringResource(if (e.source == ExpressionSource.MODEL) R.string.detail_source_model else R.string.detail_source_dictionary),
                style = t.label,
                color = c.inkMuted,
            )
        }
    }
}

@Composable
private fun ExpressionKind.label(): String = stringResource(
    when (this) {
        ExpressionKind.CHENGYU -> R.string.kind_chengyu
        ExpressionKind.IDIOM -> R.string.kind_idiom
        ExpressionKind.PROVERB -> R.string.kind_proverb
        ExpressionKind.XIEHOUYU -> R.string.kind_xiehouyu
        ExpressionKind.MEME -> R.string.kind_meme
        ExpressionKind.SLANG -> R.string.kind_slang
        ExpressionKind.WORDPLAY -> R.string.kind_wordplay
        ExpressionKind.CLASSICAL -> R.string.kind_classical
        ExpressionKind.OTHER -> R.string.kind_other
    },
)

@Composable
private fun DefinitionRow(label: String, value: String?) {
    if (value.isNullOrBlank()) return
    Row(horizontalArrangement = Arrangement.spacedBy(Spacing.x3)) {
        Text(label, style = Monet.type.label, color = Monet.colors.inkMuted, modifier = Modifier.width(80.dp))
        Text(value, style = Monet.type.body, color = Monet.colors.ink, modifier = Modifier.weight(1f))
    }
}

// ---- Loading and failure -------------------------------------------------------------------

/** Pulsing placeholders (alpha only: the design system forbids gradients and shimmer sweeps). */
@Composable
private fun DetailSkeleton() {
    val pulse by rememberInfiniteTransition(label = "skeleton").animateFloat(
        initialValue = 0.5f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(700), RepeatMode.Reverse),
        label = "alpha",
    )
    val c = Monet.colors
    val translatingDescription = stringResource(R.string.detail_translating_desc)
    Column(
        Modifier
            .alpha(pulse)
            .semantics { contentDescription = translatingDescription },
        verticalArrangement = Arrangement.spacedBy(Spacing.x3),
    ) {
        Text(stringResource(R.string.common_translating), style = Monet.type.label, color = c.inkMuted)
        listOf(1f, 0.85f, 0.6f).forEach {
            Box(Modifier.fillMaxWidth(it).height(20.dp).background(c.surfaceSunken, RoundedCornerShape(Radius.xs)))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.x2), modifier = Modifier.padding(top = Spacing.x4)) {
            repeat(5) {
                Box(Modifier.width(48.dp).height(64.dp).background(c.surfaceSunken, RoundedCornerShape(Radius.xs)))
            }
        }
    }
}

@Composable
private fun FailedBlock(state: DetailUiState.Failed, onRetry: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.x2)) {
        Text(
            state.message.asString(),
            style = Monet.type.body,
            color = Monet.colors.ink,
        )
        TextButton(onClick = onRetry) { Text(stringResource(R.string.common_try_again), style = Monet.type.label, color = Monet.colors.seal) }
    }
}

// ---- Previews ------------------------------------------------------------------------------

private val previewActions = DetailActions({}, {}, {}, {})

private fun previewState(a: Annotation) = DetailUiState.Ready(a, PinyinStyle.TONE_COLORS)

@Preview(name = "Chengyu light", showBackground = true, widthDp = 360, heightDp = 780)
@Composable
private fun PreviewChengyuLight() = MonetTheme(darkTheme = false) {
    Box(Modifier.background(Monet.colors.paper)) {
        DetailContent(previewState(FakeMonetApi.Samples.chengyu), previewActions)
    }
}

@Preview(name = "Meme dark", showBackground = true, widthDp = 360, heightDp = 780, backgroundColor = 0xFF151412)
@Composable
private fun PreviewMemeDark() = MonetTheme(darkTheme = true) {
    Box(Modifier.background(Monet.colors.paper)) {
        DetailContent(previewState(FakeMonetApi.Samples.meme), previewActions)
    }
}
