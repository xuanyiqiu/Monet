package dev.monet.app.feature.home

import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Bookmarks
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.res.pluralStringResource
import dev.monet.app.ui.components.PrimaryButton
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
import dev.monet.app.core.network.FakeMonetApi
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
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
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
    notebookDue: Int = 0,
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
            .padding(horizontal = Spacing.gutter, vertical = Spacing.x4),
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
            modifier = Modifier.fillMaxWidth().heightIn(min = 120.dp),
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
        PrimaryButton(
            text = stringResource(R.string.home_explain),
            onClick = { normalizeIncoming(field)?.let(onExplain) },
            enabled = canExplain,
            modifier = Modifier.fillMaxWidth(),
        )
        lastResult?.let { LastResultCard(it, onOpenLastResult) }
        Column(
            Modifier
                .fillMaxWidth()
                .padding(top = Spacing.x2)
                .clip(RoundedCornerShape(Radius.md))
                .background(c.surface)
                .border(1.dp, c.hairline, RoundedCornerShape(Radius.md)),
        ) {
            DestinationRow(
                icon = Icons.Outlined.Description,
                title = stringResource(R.string.home_destination_documents),
                subtitle = stringResource(R.string.home_documents_body),
                onClick = onOpenLibrary,
            )
            HorizontalDivider(color = c.hairline)
            DestinationRow(
                icon = Icons.Outlined.Bookmarks,
                title = stringResource(R.string.home_destination_notebook),
                subtitle = stringResource(R.string.home_notebook_body),
                onClick = onOpenNotebook,
                badge = if (notebookDue > 0) pluralStringResource(R.plurals.home_notebook_due, notebookDue, notebookDue) else null,
            )
            HorizontalDivider(color = c.hairline)
            DestinationRow(
                icon = Icons.Outlined.Visibility,
                title = stringResource(R.string.home_destination_lens),
                subtitle = stringResource(if (lensRunning) R.string.home_lens_on_body else R.string.home_lens_off_body),
                switch = lensRunning,
                onClick = onToggleLens,
            )
        }
    }
}

/**
 * One tappable row: icon, title, short description and a chevron (or a switch when [switch] is set).
 * The whole row is the touch target and the description wraps at large font sizes.
 */
@Composable
private fun DestinationRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    onClick: () -> Unit,
    badge: String? = null,
    switch: Boolean? = null,
) {
    val c = Monet.colors
    val t = Monet.type
    val rowModifier = if (switch != null) {
        Modifier.toggleable(value = switch, role = Role.Switch, onValueChange = { onClick() })
    } else {
        Modifier.clickable(role = Role.Button, onClick = onClick)
    }
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 64.dp)
            .then(rowModifier)
            .padding(horizontal = Spacing.x4, vertical = Spacing.x3),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.x3),
    ) {
        Icon(icon, contentDescription = null, tint = c.inkMuted)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Spacing.x1)) {
            Text(title, style = t.body, color = c.ink)
            Text(subtitle, style = t.label, color = c.inkMuted)
        }
        if (badge != null) {
            Text(badge, style = t.label, color = c.seal)
        }
        if (switch != null) {
            Switch(
                checked = switch,
                onCheckedChange = null,
                colors = SwitchDefaults.colors(
                    checkedTrackColor = c.seal,
                    checkedThumbColor = c.paper,
                    uncheckedTrackColor = c.surfaceSunken,
                    uncheckedThumbColor = c.inkFaint,
                    uncheckedBorderColor = c.hairline,
                ),
            )
        } else {
            Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, contentDescription = null, tint = c.inkFaint)
        }
    }
}

@Composable
private fun LastResultCard(annotation: Annotation, onClick: () -> Unit) {
    val c = Monet.colors
    val t = Monet.type
    val shape = RoundedCornerShape(Radius.md)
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

@Preview(name = "Home large font", showBackground = true, widthDp = 360, heightDp = 780, fontScale = 2f)
@Composable
private fun HomeLargeFont() = MonetTheme(darkTheme = false) {
    HomeScreen(
        onExplain = {}, onOpenSettings = {}, onOpenLibrary = {}, lensRunning = true, onToggleLens = {},
        notebookDue = 3, lastResult = FakeMonetApi.Samples.chengyu,
    )
}

@Preview(name = "Home dark", showBackground = true, widthDp = 360, heightDp = 640, backgroundColor = 0xFF151412)
@Composable
private fun HomeDark() = MonetTheme(darkTheme = true) { HomeScreen(onExplain = {}, onOpenSettings = {}, onOpenLibrary = {}, lensRunning = false, onToggleLens = {}) }

/** How many saved cards a review would show right now (capped like the review session). */
internal fun notebookDueCount(entries: List<dev.monet.app.core.data.NotebookEntry>, now: Long): Int =
    dev.monet.app.core.data.dueEntries(entries, now).size
