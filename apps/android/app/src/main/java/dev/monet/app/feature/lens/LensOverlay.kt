package dev.monet.app.feature.lens

import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.style.TextAlign
import dev.monet.app.core.settings.LINES_OPTIONS
import dev.monet.app.core.settings.snapLines
import dev.monet.app.ui.components.SegmentText
import dev.monet.app.ui.components.SlimSegmentedControl
import dev.monet.app.ui.components.Stepper
import dev.monet.app.ui.components.largeText
import android.view.MotionEvent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import dev.monet.app.core.settings.bubbleIdleAlpha
import dev.monet.app.core.settings.linesLabel
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import dev.monet.app.ui.theme.Monet
import dev.monet.app.ui.theme.MonetTheme
import dev.monet.app.ui.theme.Radius
import dev.monet.app.ui.theme.Spacing
import kotlinx.coroutines.delay
import androidx.compose.ui.res.stringResource
import dev.monet.app.R
import dev.monet.app.core.ui.asString

class LensOverlayActions(
    val onToggle: () -> Unit,
    val onTurnOff: () -> Unit,
    /** Raw touches on the bubble: tap, long press and drag are told apart by [BubbleTouch]. */
    val onBubbleTouch: (MotionEvent) -> Boolean,
    val onMode: (LensMode) -> Unit,
    val onLines: (Int) -> Unit,
    val onRead: () -> Unit,
    val onSelect: () -> Unit,
    val onPrev: () -> Unit,
    val onNext: () -> Unit,
    val onStopReading: () -> Unit,
    val onResumeCapture: () -> Unit,
)

val BubbleSize = 48.dp

/** The bubble's place in its window: room for it to grow while held. */
val BubbleSlot = 56.dp
private const val HELD_SCALE = 1.1f
val OverlayPillWidth = 272.dp

@Composable
fun LensOverlay(
    state: LensUiState,
    expanded: Boolean,
    rightSide: Boolean,
    actions: LensOverlayActions,
    held: Boolean = false,
) {
    var idle by remember { mutableStateOf(false) }
    // Fades to 60% after 3 s without interaction; stays solid while the pill is open.
    LaunchedEffect(held, expanded) {
        idle = false
        if (!expanded && !held) {
            delay(3_000)
            idle = true
        }
    }
    val alpha by animateFloatAsState(if (idle) bubbleIdleAlpha(state.overlayOpacity) else 1f, label = "bubbleAlpha")
    // Solid from the first frame of a touch, without waiting for the fade back in.
    val shownAlpha = if (held) 1f else alpha

    Column(
        Modifier.fillMaxWidth().alpha(shownAlpha),
        horizontalAlignment = if (rightSide) Alignment.End else Alignment.Start,
        verticalArrangement = Arrangement.spacedBy(Spacing.x2),
    ) {
        Bubble(actions, held)
        if (expanded) ModePill(state, actions)
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun Bubble(actions: LensOverlayActions, held: Boolean) {
    val c = Monet.colors
    val bubbleDescription = stringResource(R.string.lens_bubble_desc)
    val openLabel = stringResource(R.string.lens_bubble_open)
    val offLabel = stringResource(R.string.lens_bubble_off)
    val scale by animateFloatAsState(if (held) HELD_SCALE else 1f, tween(120), label = "bubbleScale")
    Box(
        Modifier
            .size(BubbleSlot)
            .semantics(mergeDescendants = true) {
                contentDescription = bubbleDescription
                role = Role.Button
                onClick(openLabel) { actions.onToggle(); true }
                onLongClick(offLabel) { actions.onTurnOff(); true }
            }
            .pointerInteropFilter(onTouchEvent = actions.onBubbleTouch),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .graphicsLayer { scaleX = scale; scaleY = scale }
                .size(BubbleSize)
                .clip(CircleShape)
                .background(c.surface)
                .border(1.dp, c.hairline, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            SealMark(Modifier.size(24.dp))
        }
    }
}

/** The custom seal glyph: a red square with three paper-colored strokes (see ic_seal). */
@Composable
fun SealMark(modifier: Modifier = Modifier) {
    val c = Monet.colors
    Canvas(modifier) {
        val u = size.width / 10f
        drawRoundRect(c.seal, Offset.Zero, size, CornerRadius(u))
        drawRect(c.paper, Offset(2.5f * u, 2.5f * u), Size(2 * u, 5 * u))
        drawRect(c.paper, Offset(5.5f * u, 2.5f * u), Size(2 * u, 2 * u))
        drawRect(c.paper, Offset(5.5f * u, 5.5f * u), Size(2 * u, 2 * u))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ModePill(state: LensUiState, actions: LensOverlayActions) {
    val c = Monet.colors
    val shape = RoundedCornerShape(Radius.lg)
    Column(
        Modifier
            .widthIn(max = OverlayPillWidth)
            // Scrolls rather than being cut where the screen is short or the font very large.
            .heightIn(max = (LocalConfiguration.current.screenHeightDp.dp - 120.dp).coerceAtLeast(160.dp))
            .background(c.surface, shape)
            .border(1.dp, c.hairline, shape)
            .verticalScroll(rememberScrollState())
            .padding(Spacing.x2),
        verticalArrangement = Arrangement.spacedBy(Spacing.x1),
    ) {
        val modes = mapOf(
            LensMode.AUTO to stringResource(R.string.lens_mode_auto),
            LensMode.SELECT to stringResource(R.string.lens_mode_select),
            LensMode.OFF to stringResource(R.string.lens_mode_off),
        )
        SlimSegmentedControl(
            options = modes.keys.toList(),
            selected = state.mode,
            onSelect = actions.onMode,
            modifier = Modifier.fillMaxWidth(),
            vertical = largeText(),
        ) { mode, selected -> SegmentText(modes.getValue(mode), selected) }
        if (state.captureLost) {
            Text(
                stringResource(R.string.lens_capture_ended),
                style = Monet.type.label,
                color = c.inkMuted,
                modifier = Modifier.padding(horizontal = Spacing.x2, vertical = Spacing.x1),
            )
            PillAction(stringResource(R.string.lens_resume_capture), Modifier.fillMaxWidth(), accent = true, onClick = actions.onResumeCapture)
        } else if (state.mode == LensMode.SELECT) {
            PillAction(stringResource(R.string.lens_select_on_screen), Modifier.fillMaxWidth(), accent = true, onClick = actions.onSelect)
        } else if (state.reading == null) {
            PillAction(stringResource(R.string.lens_start_reading), Modifier.fillMaxWidth(), accent = true, onClick = actions.onRead)
        } else {
            val reading = state.reading
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                PillIcon(Icons.Outlined.KeyboardArrowUp, stringResource(R.string.lens_prev), reading.hasPrev, actions.onPrev)
                Text(
                    reading.label.asString(),
                    style = Monet.type.label,
                    color = c.inkMuted,
                    modifier = Modifier.weight(1f),
                    textAlign = TextAlign.Center,
                )
                PillIcon(Icons.Outlined.KeyboardArrowDown, stringResource(R.string.lens_next), reading.hasNext, actions.onNext)
            }
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                PillAction(stringResource(R.string.lens_read_again), onClick = actions.onRead)
                PillAction(stringResource(R.string.lens_stop), onClick = actions.onStopReading)
            }
        }
        HorizontalDivider(Modifier.padding(horizontal = Spacing.x2), color = c.hairline)
        val linesTitle = stringResource(R.string.lens_lines_per_step)
        FlowRow(
            Modifier.fillMaxWidth().padding(start = Spacing.x2),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(linesTitle, style = Monet.type.label, color = c.inkMuted, modifier = Modifier.align(Alignment.CenterVertically))
            Stepper(
                index = LINES_OPTIONS.indexOf(snapLines(state.linesPerStep)),
                count = LINES_OPTIONS.size,
                onIndex = { actions.onLines(LINES_OPTIONS[it]) },
                label = linesTitle,
                valueText = linesLabel(state.linesPerStep).asString(),
                lessLabel = stringResource(R.string.lens_fewer_lines),
                moreLabel = stringResource(R.string.lens_more_lines),
            )
        }
    }
}

/** A quiet text action: no box, the seal colour only for the one thing to do next. */
@Composable
private fun PillAction(label: String, modifier: Modifier = Modifier, accent: Boolean = false, onClick: () -> Unit) {
    val c = Monet.colors
    Box(
        modifier
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(Radius.sm))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = Spacing.x3, vertical = Spacing.x2),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, style = Monet.type.label, color = if (accent) c.seal else c.ink, textAlign = TextAlign.Center)
    }
}

@Composable
private fun PillIcon(icon: ImageVector, description: String, enabled: Boolean, onClick: () -> Unit) {
    val c = Monet.colors
    IconButton(onClick = onClick, enabled = enabled, modifier = Modifier.size(48.dp)) {
        Icon(icon, contentDescription = description, tint = if (enabled) c.ink else c.inkFaint)
    }
}

private val previewActions = LensOverlayActions({}, {}, { false }, {}, {}, {}, {}, {}, {}, {}, {})

@Preview(name = "Lens expanded light", showBackground = true, widthDp = 320, heightDp = 220)
@Composable
private fun LensExpandedLight() = MonetTheme(darkTheme = false) {
    LensOverlay(LensUiState(running = true), expanded = true, rightSide = false, actions = previewActions)
}

@Preview(name = "Lens collapsed dark", showBackground = true, widthDp = 120, heightDp = 80, backgroundColor = 0xFF151412)
@Composable
private fun LensCollapsedDark() = MonetTheme(darkTheme = true) {
    LensOverlay(LensUiState(running = true), expanded = false, rightSide = true, actions = previewActions)
}
