package dev.monet.app.feature.settings

import androidx.annotation.StringRes
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.automirrored.outlined.ArrowForward
import androidx.compose.material.icons.outlined.BrightnessAuto
import androidx.compose.material.icons.outlined.DarkMode
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.LightMode
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import dev.monet.app.core.settings.bubbleIdleAlpha
import dev.monet.app.core.settings.readScrimAlpha
import dev.monet.app.core.settings.snapLines
import dev.monet.app.core.settings.snapOpacityPercent
import dev.monet.app.feature.detail.Speaker
import dev.monet.app.feature.detail.toneColor
import dev.monet.app.feature.lens.CardSurface
import dev.monet.app.feature.lens.CardText
import dev.monet.app.feature.lens.SealMark
import dev.monet.app.feature.lens.capture.INK_LIGHT_THEME
import dev.monet.app.feature.lens.capture.cardAlpha
import dev.monet.app.ui.components.SegmentText
import dev.monet.app.ui.components.SettingRow
import dev.monet.app.ui.components.SlimSegmentedControl
import dev.monet.app.ui.components.SnapSlider
import dev.monet.app.ui.components.Stepper
import dev.monet.app.ui.components.ValueMenu
import dev.monet.app.ui.components.largeText
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import dev.monet.app.BuildConfig
import dev.monet.app.core.network.Lang
import dev.monet.app.core.network.SourceLang
import dev.monet.app.core.settings.ChipSize
import dev.monet.app.core.settings.LINES_OPTIONS
import dev.monet.app.core.settings.OPACITY_OPTIONS
import dev.monet.app.core.settings.TtsSpeed
import dev.monet.app.core.settings.linesLabel
import dev.monet.app.core.settings.PinyinStyle
import dev.monet.app.core.settings.Settings
import dev.monet.app.core.settings.ThemeMode
import dev.monet.app.core.settings.formatVersion
import dev.monet.app.ui.theme.Monet
import dev.monet.app.ui.theme.MonetTheme
import dev.monet.app.ui.theme.Radius
import dev.monet.app.ui.theme.Spacing
import dev.monet.app.ui.components.ScreenTopBar
import dev.monet.app.ui.components.SectionLabel
import androidx.compose.ui.res.stringResource
import dev.monet.app.R
import dev.monet.app.core.ui.asString

class SettingsActions(
    val onBack: () -> Unit,
    val onTargetLang: (Lang) -> Unit,
    val onPinyinStyle: (PinyinStyle) -> Unit,
    val onLinesPerStep: (Int) -> Unit,
    val onThemeMode: (ThemeMode) -> Unit,
    val onSourceLang: (SourceLang) -> Unit = {},
    val onOverlayOpacity: (Int) -> Unit = {},
    val onChipSize: (ChipSize) -> Unit = {},
    val onTtsSpeed: (TtsSpeed) -> Unit = {},
    val onUseFakeApi: (Boolean) -> Unit,
    val onApiBaseUrl: (String) -> Unit,
    val onAuthToken: (String) -> Unit,
    val onReplayIntro: () -> Unit,
    val onSignOut: () -> Unit,
)

@Composable
fun SettingsScreen(
    settings: Settings,
    actions: SettingsActions,
    modifier: Modifier = Modifier,
    signedIn: Boolean = false,
) {
    val c = Monet.colors
    Column(
        modifier
            .fillMaxSize()
            .background(c.paper)
            .systemBarsPadding()
            .padding(horizontal = Spacing.gutter),
    ) {
        ScreenTopBar(stringResource(R.string.settings_title), actions.onBack)
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(bottom = Spacing.x4),
            verticalArrangement = Arrangement.spacedBy(Spacing.x4),
        ) {
            Group(stringResource(R.string.settings_group_languages)) { Languages(settings, actions) }
            Group(stringResource(R.string.settings_group_reading)) {
                Pinyin(settings.pinyinStyle, actions.onPinyinStyle)
                RowDivider()
                LinesPerStep(settings.linesPerStep, actions.onLinesPerStep)
            }
            Group(stringResource(R.string.settings_group_lens)) { LensLook(settings, actions) }
            Group(stringResource(R.string.settings_group_voice)) { Voice(settings, actions.onTtsSpeed) }
            Group(stringResource(R.string.settings_group_appearance)) { Theme(settings.themeMode, actions.onThemeMode) }
            if (signedIn) {
                Group(stringResource(R.string.settings_group_account)) {
                    ActionRow(stringResource(R.string.settings_sign_out), actions.onSignOut)
                }
            }
            Group(stringResource(R.string.settings_group_about)) {
                SettingRow(stringResource(R.string.settings_version)) {
                    Text(
                        stringResource(R.string.settings_about_version, formatVersion(BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE)),
                        style = Monet.type.label,
                        color = c.inkMuted,
                    )
                }
            }
            Developer(settings, actions)
        }
    }
}

/** A short label over a card; rows inside are separated by hairlines. */
@Composable
private fun Group(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.x2)) {
        SectionLabel(title, Modifier.padding(horizontal = Spacing.x1).semantics { heading() })
        Card(content)
    }
}

@Composable
private fun Card(content: @Composable ColumnScope.() -> Unit) {
    val c = Monet.colors
    val shape = RoundedCornerShape(Radius.md)
    Column(Modifier.fillMaxWidth().clip(shape).background(c.surface).border(1.dp, c.hairline, shape), content = content)
}

@Composable
private fun RowDivider() = HorizontalDivider(Modifier.padding(horizontal = Spacing.x4), color = Monet.colors.hairline)

@Composable
private fun ActionRow(text: String, onClick: () -> Unit) {
    Box(
        Modifier.fillMaxWidth().heightIn(min = 52.dp).clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = Spacing.x4, vertical = Spacing.x2),
        contentAlignment = Alignment.CenterStart,
    ) {
        Text(text, style = Monet.type.body, color = Monet.colors.seal)
    }
}

// ---- Languages --------------------------------------------------------------------------------

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Languages(settings: Settings, actions: SettingsActions) {
    val auto = stringResource(R.string.settings_lang_auto)
    FlowRow(
        Modifier.fillMaxWidth().padding(horizontal = Spacing.x2, vertical = Spacing.x2),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        ValueMenu(
            caption = stringResource(R.string.settings_from),
            options = SourceLang.entries,
            selected = settings.sourceLang,
            text = {
                when (it) {
                    SourceLang.AUTO -> auto
                    SourceLang.ZH -> "中文"
                    SourceLang.ES -> "Español"
                    SourceLang.EN -> "English"
                }
            },
            onSelect = actions.onSourceLang,
        )
        Icon(
            Icons.AutoMirrored.Outlined.ArrowForward,
            contentDescription = null,
            tint = Monet.colors.inkFaint,
            modifier = Modifier.align(Alignment.CenterVertically).padding(horizontal = Spacing.x2).size(20.dp),
        )
        ValueMenu(
            caption = stringResource(R.string.settings_into),
            options = Lang.entries,
            selected = settings.targetLang,
            text = {
                when (it) {
                    Lang.ZH -> "中文"
                    Lang.ES -> "Español"
                    Lang.EN -> "English"
                }
            },
            onSelect = actions.onTargetLang,
        )
    }
}

// ---- Reading ----------------------------------------------------------------------------------

/** The word every pinyin choice is drawn with: two different tones, so the colours show. */
private const val SAMPLE_HANZI = "中文"

@Composable
private fun Pinyin(selected: PinyinStyle, onSelect: (PinyinStyle) -> Unit) {
    val c = Monet.colors
    val names = mapOf(
        PinyinStyle.TONE_COLORS to stringResource(R.string.settings_pinyin_tone_colors),
        PinyinStyle.TONE_MARKS to stringResource(R.string.settings_pinyin_tone_marks),
        PinyinStyle.NUMBERED to stringResource(R.string.settings_pinyin_numbers),
        PinyinStyle.OFF to stringResource(R.string.settings_pinyin_off),
    )
    Column(Modifier.padding(horizontal = Spacing.x4, vertical = Spacing.x2), verticalArrangement = Arrangement.spacedBy(Spacing.x1)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(stringResource(R.string.settings_pinyin), style = Monet.type.body, color = c.ink)
            Text(names.getValue(selected), style = Monet.type.label, color = c.inkMuted)
        }
        SlimSegmentedControl(
            options = names.keys.toList(),
            selected = selected,
            onSelect = onSelect,
            modifier = Modifier.fillMaxWidth(),
            vertical = largeText(),
            description = names::getValue,
        ) { style, _ ->
            // The sample is a picture of the style; TalkBack reads the style's name instead.
            Column(Modifier.clearAndSetSemantics {}, horizontalAlignment = Alignment.CenterHorizontally) {
                val pinyin = when (style) {
                    PinyinStyle.TONE_COLORS -> buildAnnotatedString {
                        withStyle(SpanStyle(color = toneColor(1, c))) { append("zhōng") }
                        append(" ")
                        withStyle(SpanStyle(color = toneColor(2, c))) { append("wén") }
                    }
                    PinyinStyle.TONE_MARKS -> AnnotatedString("zhōng wén")
                    PinyinStyle.NUMBERED -> AnnotatedString("zhong1 wen2")
                    PinyinStyle.OFF -> AnnotatedString(" ")
                }
                Text(pinyin, style = Monet.type.ruby, color = c.ink, textAlign = TextAlign.Center)
                Text(SAMPLE_HANZI, style = Monet.type.body, color = c.ink)
            }
        }
    }
}

@Composable
private fun LinesPerStep(lines: Int, onSelect: (Int) -> Unit) {
    val title = stringResource(R.string.lens_lines_per_step)
    SettingRow(title) {
        Stepper(
            index = LINES_OPTIONS.indexOf(snapLines(lines)),
            count = LINES_OPTIONS.size,
            onIndex = { onSelect(LINES_OPTIONS[it]) },
            label = title,
            valueText = linesLabel(lines).asString(),
            lessLabel = stringResource(R.string.lens_fewer_lines),
            moreLabel = stringResource(R.string.lens_more_lines),
        )
    }
}

// ---- Lens look --------------------------------------------------------------------------------

@Composable
private fun LensLook(settings: Settings, actions: SettingsActions) {
    LensPreview(settings.overlayOpacity, settings.chipSize, settings.targetLang)
    val sizes = ChipSize.entries
    val sizeNames = listOf(
        stringResource(R.string.settings_size_small),
        stringResource(R.string.settings_size_normal),
        stringResource(R.string.settings_size_large),
    )
    SliderRow(
        title = stringResource(R.string.settings_opacity),
        valueText = "${settings.overlayOpacity}%",
        index = OPACITY_OPTIONS.indexOf(snapOpacityPercent(settings.overlayOpacity)),
        stops = OPACITY_OPTIONS.size,
        onIndex = { actions.onOverlayOpacity(OPACITY_OPTIONS[it]) },
    )
    RowDivider()
    SliderRow(
        title = stringResource(R.string.settings_text_size),
        valueText = sizeNames[settings.chipSize.ordinal],
        index = settings.chipSize.ordinal,
        stops = sizes.size,
        onIndex = { actions.onChipSize(sizes[it]) },
    )
}

@Composable
private fun SliderRow(title: String, valueText: String, index: Int, stops: Int, onIndex: (Int) -> Unit) {
    val c = Monet.colors
    Column(Modifier.padding(start = Spacing.x4, end = Spacing.x4, top = Spacing.x3)) {
        Row(Modifier.fillMaxWidth().clearAndSetSemantics {}, horizontalArrangement = Arrangement.SpaceBetween) {
            Text(title, style = Monet.type.body, color = c.ink, modifier = Modifier.weight(1f))
            Text(valueText, style = Monet.type.label, color = c.inkMuted)
        }
        SnapSlider(index, stops, onIndex, label = title, valueText = valueText)
    }
}

internal class PreviewSample(@StringRes val source: Int, @StringRes val translation: Int)

/** What the preview translates follows "Into", not the app's language. */
internal fun previewSample(target: Lang): PreviewSample = when (target) {
    Lang.ES -> PreviewSample(R.string.settings_preview_zh, R.string.settings_preview_es)
    Lang.EN -> PreviewSample(R.string.settings_preview_zh, R.string.settings_preview_en)
    Lang.ZH -> PreviewSample(R.string.settings_preview_en, R.string.settings_preview_zh)
}

/** A page with the Lens over it: the card at the chosen text size and the resting bubble at the chosen opacity. */
@Composable
private fun LensPreview(opacity: Int, size: ChipSize, target: Lang) {
    val sample = previewSample(target)
    val c = Monet.colors
    val t = Monet.type
    val bubbleAlpha by animateFloatAsState(bubbleIdleAlpha(opacity), tween(120), label = "previewBubble")
    val cardAlpha by animateFloatAsState(
        cardAlpha((readScrimAlpha(opacity) + 0.05f).coerceAtMost(0.95f), INK_LIGHT_THEME),
        tween(120),
        label = "previewCard",
    )
    val scale by animateFloatAsState(size.scale, tween(120), label = "previewText")
    Column(
        Modifier
            .fillMaxWidth()
            .background(c.paper)
            .padding(Spacing.x3)
            .clearAndSetSemantics {},
        verticalArrangement = Arrangement.spacedBy(Spacing.x2),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(sample.source), style = t.body, color = c.ink, modifier = Modifier.weight(1f))
            Box(
                Modifier
                    .alpha(bubbleAlpha)
                    .size(40.dp)
                    .background(c.surface, CircleShape)
                    .border(1.dp, c.hairline, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                SealMark(Modifier.size(20.dp))
            }
        }
        Text(
            stringResource(sample.translation),
            style = t.reading.copy(fontSize = t.reading.fontSize * scale, lineHeight = t.reading.lineHeight * scale),
            color = CardText,
            modifier = Modifier
                .fillMaxWidth()
                .background(CardSurface.copy(alpha = cardAlpha), RoundedCornerShape(Radius.md))
                .padding(horizontal = Spacing.x4, vertical = Spacing.x2),
        )
    }
}

// ---- Voice and appearance ---------------------------------------------------------------------

@Composable
private fun Voice(settings: Settings, onSelect: (TtsSpeed) -> Unit) {
    val context = LocalContext.current
    val speaker = if (LocalInspectionMode.current) null else remember { Speaker(context) }
    DisposableEffect(speaker) { onDispose { speaker?.shutdown() } }
    val names = mapOf(
        TtsSpeed.SLOW to stringResource(R.string.settings_speed_slow),
        TtsSpeed.NORMAL to stringResource(R.string.settings_speed_normal),
        TtsSpeed.FAST to stringResource(R.string.settings_speed_fast),
    )
    Column(Modifier.padding(horizontal = Spacing.x4, vertical = Spacing.x2), verticalArrangement = Arrangement.spacedBy(Spacing.x1)) {
        Text(stringResource(R.string.settings_speech_speed), style = Monet.type.body, color = Monet.colors.ink)
        SlimSegmentedControl(
            options = names.keys.toList(),
            selected = settings.ttsSpeed,
            onSelect = { speed ->
                onSelect(speed)
                // Say something at the new speed, in the language being read.
                val (lang, sample) = when (settings.sourceLang) {
                    SourceLang.ES -> Lang.ES to "Hola, mucho gusto."
                    SourceLang.EN -> Lang.EN to "Nice to meet you."
                    SourceLang.ZH, SourceLang.AUTO -> Lang.ZH to "你好，很高兴认识你。"
                }
                speaker?.speed = speed
                speaker?.speak(sample, lang, slow = false)
            },
            modifier = Modifier.fillMaxWidth(),
            vertical = largeText(),
        ) { speed, selected -> SegmentText(names.getValue(speed), selected) }
    }
}

@Composable
private fun Theme(selected: ThemeMode, onSelect: (ThemeMode) -> Unit) {
    val c = Monet.colors
    val names = mapOf(
        ThemeMode.SYSTEM to stringResource(R.string.settings_theme_system),
        ThemeMode.LIGHT to stringResource(R.string.settings_theme_light),
        ThemeMode.DARK to stringResource(R.string.settings_theme_dark),
    )
    SettingRow(stringResource(R.string.settings_theme)) {
        SlimSegmentedControl(
            options = names.keys.toList(),
            selected = selected,
            onSelect = onSelect,
            modifier = Modifier.width(168.dp),
            description = names::getValue,
        ) { mode, on ->
            val icon = when (mode) {
                ThemeMode.SYSTEM -> Icons.Outlined.BrightnessAuto
                ThemeMode.LIGHT -> Icons.Outlined.LightMode
                ThemeMode.DARK -> Icons.Outlined.DarkMode
            }
            Icon(icon, contentDescription = null, tint = if (on) c.seal else c.inkMuted, modifier = Modifier.size(20.dp))
        }
    }
}

// ---- Developer --------------------------------------------------------------------------------

@Composable
private fun Developer(settings: Settings, actions: SettingsActions) {
    val c = Monet.colors
    var open by rememberSaveable { mutableStateOf(false) }
    val state = stringResource(if (open) R.string.settings_expanded else R.string.settings_collapsed)
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.x2)) {
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .clip(RoundedCornerShape(Radius.sm))
                .clickable(role = Role.Button) { open = !open }
                .semantics(mergeDescendants = true) { stateDescription = state }
                .padding(horizontal = Spacing.x1),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(stringResource(R.string.settings_developer), style = Monet.type.label, color = c.inkMuted, modifier = Modifier.weight(1f))
            Icon(if (open) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, contentDescription = null, tint = c.inkMuted)
        }
        if (open) {
            Card {
                SettingRow(stringResource(R.string.settings_sample_data)) {
                    Switch(
                        checked = settings.useFakeApi,
                        onCheckedChange = actions.onUseFakeApi,
                        colors = SwitchDefaults.colors(
                            checkedTrackColor = c.seal,
                            checkedThumbColor = c.paper,
                            uncheckedTrackColor = c.surfaceSunken,
                            uncheckedThumbColor = c.inkFaint,
                            uncheckedBorderColor = c.hairline,
                        ),
                    )
                }
                if (!settings.useFakeApi) {
                    Column(Modifier.padding(horizontal = Spacing.x4), verticalArrangement = Arrangement.spacedBy(Spacing.x2)) {
                        CommitField(stringResource(R.string.settings_server_url), settings.apiBaseUrl, actions.onApiBaseUrl)
                        CommitField(stringResource(R.string.settings_access_token), settings.authToken, actions.onAuthToken)
                    }
                }
                ActionRow(stringResource(R.string.settings_replay_intro), actions.onReplayIntro)
            }
        }
    }
}

/** Text field persisted on every edit; the local copy keeps the cursor stable while DataStore catches up. */
@Composable
private fun CommitField(label: String, value: String, onCommit: (String) -> Unit) {
    val c = Monet.colors
    var text by remember(value) { mutableStateOf(value) }
    TextField(
        value = text,
        onValueChange = { text = it; onCommit(it) },
        label = { Text(label, style = Monet.type.label) },
        singleLine = true,
        textStyle = Monet.type.body.copy(color = c.ink),
        shape = RoundedCornerShape(Radius.sm),
        colors = TextFieldDefaults.colors(
            focusedContainerColor = c.surfaceSunken,
            unfocusedContainerColor = c.surfaceSunken,
            focusedIndicatorColor = Color.Transparent,
            unfocusedIndicatorColor = Color.Transparent,
            cursorColor = c.seal,
            focusedLabelColor = c.inkMuted,
            unfocusedLabelColor = c.inkMuted,
        ),
        modifier = Modifier.fillMaxWidth(),
    )
}

private val previewActions = SettingsActions(
    onBack = {}, onTargetLang = {}, onPinyinStyle = {}, onLinesPerStep = {}, onThemeMode = {}, onUseFakeApi = {},
    onApiBaseUrl = {}, onAuthToken = {}, onReplayIntro = {}, onSignOut = {},
)

@Preview(name = "Settings light", showBackground = true, widthDp = 360, heightDp = 780)
@Composable
private fun SettingsLight() = MonetTheme(darkTheme = false) { SettingsScreen(Settings(useFakeApi = false), previewActions) }

@Preview(name = "Settings dark", showBackground = true, widthDp = 360, heightDp = 780, backgroundColor = 0xFF151412)
@Composable
private fun SettingsDark() = MonetTheme(darkTheme = true) { SettingsScreen(Settings(), previewActions) }

@Preview(name = "Settings 200%", showBackground = true, widthDp = 360, heightDp = 1600, fontScale = 2f)
@Composable
private fun SettingsLarge() = MonetTheme(darkTheme = false) { SettingsScreen(Settings(), previewActions, signedIn = true) }
