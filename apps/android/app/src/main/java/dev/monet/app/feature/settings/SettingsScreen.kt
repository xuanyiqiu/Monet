package dev.monet.app.feature.settings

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
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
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
    val t = Monet.type
    Column(
        modifier
            .fillMaxSize()
            .background(c.paper)
            .systemBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = Spacing.gutter, vertical = Spacing.x2),
        verticalArrangement = Arrangement.spacedBy(Spacing.x6),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = actions.onBack) {
                Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = stringResource(R.string.common_back), tint = c.ink)
            }
            Text(stringResource(R.string.settings_title), style = t.title, color = c.ink)
        }

        Group(stringResource(R.string.settings_group_translate_into)) {
            Choices(
                options = listOf(Lang.ZH to "中文", Lang.ES to "Español", Lang.EN to "English"),
                selected = settings.targetLang,
                onSelect = actions.onTargetLang,
            )
        }
        Group(stringResource(R.string.settings_group_text_language)) {
            Choices(
                options = listOf(
                    SourceLang.AUTO to stringResource(R.string.settings_lang_auto),
                    SourceLang.ZH to "中文",
                    SourceLang.ES to "Español",
                    SourceLang.EN to "English",
                ),
                selected = settings.sourceLang,
                onSelect = actions.onSourceLang,
                description = stringResource(R.string.settings_text_language_desc),
            )
        }
        Group(stringResource(R.string.settings_group_pinyin)) {
            Choices(
                options = listOf(
                    PinyinStyle.TONE_COLORS to stringResource(R.string.settings_pinyin_tone_colors),
                    PinyinStyle.TONE_MARKS to stringResource(R.string.settings_pinyin_tone_marks),
                    PinyinStyle.NUMBERED to stringResource(R.string.settings_pinyin_numbers),
                    PinyinStyle.OFF to stringResource(R.string.settings_pinyin_off),
                ),
                selected = settings.pinyinStyle,
                onSelect = actions.onPinyinStyle,
            )
        }
        Group(stringResource(R.string.settings_group_lines)) {
            Choices(
                options = LINES_OPTIONS.map { it to linesLabel(it).asString() },
                selected = settings.linesPerStep,
                onSelect = actions.onLinesPerStep,
                description = stringResource(R.string.settings_lines_desc),
            )
        }
        Group(stringResource(R.string.settings_group_opacity)) {
            Choices(
                options = OPACITY_OPTIONS.map { it to "$it%" },
                selected = settings.overlayOpacity,
                onSelect = actions.onOverlayOpacity,
                description = stringResource(R.string.settings_opacity_desc),
            )
        }
        Group(stringResource(R.string.settings_group_chip_size)) {
            Choices(
                options = listOf(ChipSize.SMALL to stringResource(R.string.settings_size_small), ChipSize.NORMAL to stringResource(R.string.settings_size_normal), ChipSize.LARGE to stringResource(R.string.settings_size_large)),
                selected = settings.chipSize,
                onSelect = actions.onChipSize,
                description = stringResource(R.string.settings_chip_size_desc),
            )
        }
        Group(stringResource(R.string.settings_group_speech)) {
            Choices(
                options = listOf(TtsSpeed.SLOW to stringResource(R.string.settings_speed_slow), TtsSpeed.NORMAL to stringResource(R.string.settings_speed_normal), TtsSpeed.FAST to stringResource(R.string.settings_speed_fast)),
                selected = settings.ttsSpeed,
                onSelect = actions.onTtsSpeed,
                description = stringResource(R.string.settings_speech_desc),
            )
        }
        Group(stringResource(R.string.settings_group_theme)) {
            Choices(
                options = listOf(ThemeMode.SYSTEM to stringResource(R.string.settings_theme_system), ThemeMode.LIGHT to stringResource(R.string.settings_theme_light), ThemeMode.DARK to stringResource(R.string.settings_theme_dark)),
                selected = settings.themeMode,
                onSelect = actions.onThemeMode,
            )
        }

        if (signedIn) {
            HorizontalDivider(color = c.hairline)
            Group(stringResource(R.string.settings_group_account)) {
                TextButton(onClick = actions.onSignOut) {
                    Text(stringResource(R.string.settings_sign_out), style = t.label, color = c.seal)
                }
            }
        }

        HorizontalDivider(color = c.hairline)
        Group(stringResource(R.string.settings_group_developer)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.settings_sample_data), style = t.body, color = c.ink, modifier = Modifier.weight(1f))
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
                CommitField(stringResource(R.string.settings_server_url), settings.apiBaseUrl, actions.onApiBaseUrl)
                CommitField(stringResource(R.string.settings_access_token), settings.authToken, actions.onAuthToken)
            }
            TextButton(onClick = actions.onReplayIntro) {
                Text(stringResource(R.string.settings_replay_intro), style = t.label, color = c.seal)
            }
        }

        HorizontalDivider(color = c.hairline)
        Group(stringResource(R.string.settings_group_about)) {
            Text(stringResource(R.string.settings_about_version, formatVersion(BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE)), style = t.body, color = c.inkMuted)
        }
    }
}

@Composable
private fun Group(title: String, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.x2)) {
        Text(title, style = Monet.type.label, color = Monet.colors.inkMuted)
        content()
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun <T> Choices(
    options: List<Pair<T, String>>,
    selected: T,
    onSelect: (T) -> Unit,
    description: String? = null,
) {
    FlowRow(
        modifier = if (description != null) Modifier.semantics { contentDescription = description } else Modifier,
        horizontalArrangement = Arrangement.spacedBy(Spacing.x2),
        verticalArrangement = Arrangement.spacedBy(Spacing.x2),
    ) {
        options.forEach { (value, label) -> Chip(label, value == selected) { onSelect(value) } }
    }
}

@Composable
private fun Chip(label: String, selected: Boolean, onClick: () -> Unit) {
    val c = Monet.colors
    Text(
        label,
        style = Monet.type.body,
        color = if (selected) c.seal else c.ink,
        modifier = Modifier
            .heightIn(min = 48.dp)
            .background(if (selected) c.sealSoft else Color.Transparent, RoundedCornerShape(Radius.sm))
            .border(1.dp, if (selected) c.seal else c.hairline, RoundedCornerShape(Radius.sm))
            .semantics { role = Role.RadioButton; this.selected = selected }
            .clickable(onClick = onClick)
            .padding(horizontal = Spacing.x4, vertical = Spacing.x3),
    )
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
