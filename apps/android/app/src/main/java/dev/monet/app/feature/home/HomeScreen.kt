package dev.monet.app.feature.home

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import dev.monet.app.core.network.Annotation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import dev.monet.app.ui.theme.Monet
import dev.monet.app.ui.theme.MonetTheme
import dev.monet.app.ui.theme.Radius
import dev.monet.app.ui.theme.Spacing
import androidx.compose.ui.res.stringResource
import dev.monet.app.R

@Composable
fun HomeScreen(
    onExplain: (String) -> Unit,
    onOpenSettings: () -> Unit,
    onOpenLibrary: () -> Unit,
    lensRunning: Boolean,
    onToggleLens: () -> Unit,
    modifier: Modifier = Modifier,
    onOpenNotebook: () -> Unit = {},
    lastResult: Annotation? = null,
    onOpenLastResult: () -> Unit = {},
) {
    val c = Monet.colors
    val t = Monet.type
    var field by rememberSaveable { mutableStateOf("") }
    val canExplain = normalizeIncoming(field) != null

    Column(
        modifier
            .fillMaxSize()
            .background(c.paper)
            .systemBarsPadding()
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = Spacing.gutter, vertical = Spacing.x6),
        verticalArrangement = Arrangement.spacedBy(Spacing.x4),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text("Monet", style = t.display, color = c.ink)
            IconButton(onClick = onOpenSettings) {
                Icon(Icons.Outlined.Settings, contentDescription = stringResource(R.string.settings_title), tint = c.inkMuted)
            }
        }
        Text(
            stringResource(R.string.home_intro),
            style = t.body,
            color = c.inkMuted,
        )
        TextField(
            value = field,
            onValueChange = { field = it.take(MAX_TEXT_LENGTH) },
            modifier = Modifier.fillMaxWidth().heightIn(min = 140.dp),
            textStyle = t.reading.copy(color = c.ink),
            placeholder = { Text(stringResource(R.string.home_input_hint), style = t.reading, color = c.inkFaint) },
            shape = RoundedCornerShape(Radius.sm),
            colors = TextFieldDefaults.colors(
                focusedContainerColor = c.surfaceSunken,
                unfocusedContainerColor = c.surfaceSunken,
                focusedIndicatorColor = Color.Transparent,
                unfocusedIndicatorColor = Color.Transparent,
                cursorColor = c.seal,
            ),
        )
        Button(
            onClick = {
                normalizeIncoming(field)?.let {
                    onExplain(it)
                }
            },
            enabled = canExplain,
            shape = RoundedCornerShape(Radius.sm),
            colors = ButtonDefaults.buttonColors(
                containerColor = c.seal,
                contentColor = c.paper,
                disabledContainerColor = c.surfaceSunken,
                disabledContentColor = c.inkFaint,
            ),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(stringResource(R.string.home_explain), style = t.label)
        }
        lastResult?.let { LastResultCard(it, onOpenLastResult) }
        HorizontalDivider(color = c.hairline, modifier = Modifier.padding(vertical = Spacing.x2))
        Text(stringResource(R.string.home_section_documents), style = t.label, color = c.inkMuted)
        Text(stringResource(R.string.home_documents_body), style = t.body, color = c.inkMuted)
        OutlinedButton(
            onClick = onOpenLibrary,
            shape = RoundedCornerShape(Radius.sm),
            border = BorderStroke(1.dp, c.seal),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(stringResource(R.string.home_open_library), style = t.label, color = c.seal)
        }
        HorizontalDivider(color = c.hairline, modifier = Modifier.padding(vertical = Spacing.x2))
        Text(stringResource(R.string.home_section_notebook), style = t.label, color = c.inkMuted)
        Text(stringResource(R.string.home_notebook_body), style = t.body, color = c.inkMuted)
        OutlinedButton(
            onClick = onOpenNotebook,
            shape = RoundedCornerShape(Radius.sm),
            border = BorderStroke(1.dp, c.seal),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(stringResource(R.string.home_open_notebook), style = t.label, color = c.seal)
        }
        HorizontalDivider(color = c.hairline, modifier = Modifier.padding(vertical = Spacing.x2))
        Text(stringResource(R.string.home_section_lens), style = t.label, color = c.inkMuted)
        Text(
            stringResource(if (lensRunning) R.string.home_lens_on_body else R.string.home_lens_off_body),
            style = t.body,
            color = c.inkMuted,
        )
        OutlinedButton(
            onClick = onToggleLens,
            shape = RoundedCornerShape(Radius.sm),
            border = BorderStroke(1.dp, if (lensRunning) c.hairline else c.seal),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                stringResource(if (lensRunning) R.string.home_lens_turn_off else R.string.home_lens_turn_on),
                style = t.label,
                color = if (lensRunning) c.ink else c.seal,
            )
        }
    }
}

@Composable
private fun LastResultCard(annotation: Annotation, onClick: () -> Unit) {
    val c = Monet.colors
    val t = Monet.type
    val shape = RoundedCornerShape(Radius.sm)
    val meaning = lastResultMeaning(annotation)
    val description = stringResource(R.string.home_last_result_label, annotation.text, meaning)
    Column(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(c.surface)
            .border(1.dp, c.hairline, shape)
            .clickable(onClick = onClick)
            .semantics(mergeDescendants = true) {
                contentDescription = description
            }
            .padding(Spacing.x4),
        verticalArrangement = Arrangement.spacedBy(Spacing.x2),
    ) {
        Text(stringResource(R.string.home_section_last_result), style = t.label, color = c.inkMuted)
        Text(annotation.text, style = t.reading, color = c.ink, maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (meaning.isNotEmpty()) {
            Text(meaning, style = t.body, color = c.inkMuted, maxLines = 4, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** The text shown under the source: the translation, or the model-unavailable note when there is none. */
internal fun lastResultMeaning(annotation: Annotation): String =
    annotation.translation.ifBlank { annotation.note.orEmpty() }.trim()

@Preview(name = "Home light", showBackground = true, widthDp = 360, heightDp = 640)
@Composable
private fun HomeLight() = MonetTheme(darkTheme = false) { HomeScreen(onExplain = {}, onOpenSettings = {}, onOpenLibrary = {}, lensRunning = false, onToggleLens = {}) }

@Preview(name = "Home dark", showBackground = true, widthDp = 360, heightDp = 640, backgroundColor = 0xFF151412)
@Composable
private fun HomeDark() = MonetTheme(darkTheme = true) { HomeScreen(onExplain = {}, onOpenSettings = {}, onOpenLibrary = {}, lensRunning = false, onToggleLens = {}) }
