package dev.monet.app.ui.components

import android.provider.Settings
import android.view.HapticFeedbackConstants
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.Remove
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.monet.app.ui.theme.Monet
import dev.monet.app.ui.theme.MonetTheme
import dev.monet.app.ui.theme.Radius
import dev.monet.app.ui.theme.Spacing
import kotlin.math.roundToInt

private const val MOTION_MS = 160

/** True when the font is large enough that side-by-side text choices would be cut: stack them. */
@Composable
fun largeText(): Boolean = LocalDensity.current.fontScale > 1.3f

/** A light tick for a control that snaps; silent when the user removed animations. */
@Composable
fun rememberSnapTick(): () -> Unit {
    val view = LocalView.current
    val context = LocalContext.current
    return remember(view, context) {
        {
            val scale = Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
            if (scale != 0f) view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        }
    }
}

/**
 * A slim track with a thumb that slides under the selected choice. Each choice is at least 48dp tall
 * to touch, while the drawn track is slimmer. With [vertical] the choices are stacked.
 */
@Composable
fun <T> SlimSegmentedControl(
    options: List<T>,
    selected: T,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    vertical: Boolean = false,
    /** What TalkBack reads for a choice that is drawn rather than written. */
    description: (T) -> String? = { null },
    content: @Composable (option: T, selected: Boolean) -> Unit,
) {
    val c = Monet.colors
    val index = options.indexOf(selected)
    val position by animateFloatAsState(
        index.coerceAtLeast(0).toFloat(),
        tween(MOTION_MS, easing = LinearOutSlowInEasing),
        label = "segment",
    )

    @Composable
    fun Choice(option: T, itemModifier: Modifier) {
        val isSelected = option == selected
        val spoken = description(option)
        Box(
            itemModifier
                .heightIn(min = 48.dp)
                .clip(RoundedCornerShape(Radius.sm))
                .selectable(selected = isSelected, role = Role.RadioButton) { onSelect(option) }
                .then(if (spoken == null) Modifier else Modifier.semantics { contentDescription = spoken })
                .padding(horizontal = Spacing.x1, vertical = Spacing.x2),
            contentAlignment = Alignment.Center,
        ) {
            content(option, isSelected)
        }
    }

    if (vertical) {
        Column(modifier.background(c.surfaceSunken, RoundedCornerShape(Radius.sm)).selectableGroup()) {
            options.forEach { option ->
                val fill = if (option == selected) Modifier.background(c.sealSoft, RoundedCornerShape(Radius.sm)) else Modifier
                Choice(option, fill.fillMaxWidth())
            }
        }
    } else {
        Row(
            modifier
                .height(IntrinsicSize.Min)
                .drawBehind {
                    val inset = 4.dp.toPx()
                    val radius = CornerRadius(Radius.sm.toPx())
                    drawRoundRect(c.surfaceSunken, Offset(0f, inset), Size(size.width, size.height - 2 * inset), radius)
                    if (index < 0) return@drawBehind
                    val width = size.width / options.size
                    val at = if (layoutDirection == LayoutDirection.Rtl) options.lastIndex - position else position
                    val gap = 2.dp.toPx()
                    val topLeft = Offset(at * width + gap, inset + gap)
                    val thumb = Size(width - 2 * gap, size.height - 2 * (inset + gap))
                    drawRoundRect(c.surface, topLeft, thumb, radius)
                    drawRoundRect(c.sealSoft, topLeft, thumb, radius)
                    drawRoundRect(c.hairline, topLeft, thumb, radius, style = Stroke(1.dp.toPx()))
                }
                .selectableGroup(),
        ) {
            options.forEach { Choice(it, Modifier.weight(1f).fillMaxHeight()) }
        }
    }
}

/** The usual text content of a [SlimSegmentedControl] choice. */
@Composable
fun SegmentText(text: String, selected: Boolean) {
    val c = Monet.colors
    Text(text, style = Monet.type.label, color = if (selected) c.seal else c.inkMuted, textAlign = TextAlign.Center)
}

/**
 * A slim slider over [stops] snap points. The thumb follows the finger and [onIndex] fires as it
 * passes each stop. TalkBack reads [valueText] and adjusts it one stop at a time.
 */
@Composable
fun SnapSlider(
    index: Int,
    stops: Int,
    onIndex: (Int) -> Unit,
    label: String,
    valueText: String,
    modifier: Modifier = Modifier,
) {
    val c = Monet.colors
    val tick = rememberSnapTick()
    val current by rememberUpdatedState(index)
    val change by rememberUpdatedState(onIndex)
    var dragFraction by remember { mutableStateOf<Float?>(null) }
    val rest by animateFloatAsState(index / (stops - 1f), tween(MOTION_MS, easing = LinearOutSlowInEasing), label = "slider")
    val thumb = 10.dp
    // Left to right in every language: the touches below are measured from the left.
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Canvas(
            modifier
                .fillMaxWidth()
                .height(48.dp)
                .semantics(mergeDescendants = true) {
                    contentDescription = label
                    stateDescription = valueText
                    progressBarRangeInfo = ProgressBarRangeInfo(index.toFloat(), 0f..(stops - 1f), stops - 2)
                    setProgress { value ->
                        val next = value.roundToInt().coerceIn(0, stops - 1)
                        if (next != current) change(next)
                        true
                    }
                }
                .pointerInput(stops) {
                    detectTapGestures { at ->
                        val next = (fractionAt(at.x, size.width.toFloat(), thumb.toPx()) * (stops - 1)).roundToInt()
                        if (next != current) {
                            tick()
                            change(next)
                        }
                    }
                }
                .pointerInput(stops) {
                    var last = 0
                    detectHorizontalDragGestures(
                        onDragStart = { last = current },
                        onDragEnd = { dragFraction = null },
                        onDragCancel = { dragFraction = null },
                    ) { pointer, _ ->
                        pointer.consume()
                        val fraction = fractionAt(pointer.position.x, size.width.toFloat(), thumb.toPx())
                        dragFraction = fraction
                        val next = (fraction * (stops - 1)).roundToInt()
                        if (next != last) {
                            last = next
                            tick()
                            change(next)
                        }
                    }
                },
        ) {
            val r = thumb.toPx()
            val y = size.height / 2
            val span = size.width - 2 * r
            fun x(fraction: Float) = r + span * fraction
            val at = dragFraction ?: rest
            drawLine(c.surfaceSunken, Offset(r, y), Offset(size.width - r, y), 4.dp.toPx(), StrokeCap.Round)
            drawLine(c.seal, Offset(x(0f), y), Offset(x(at), y), 4.dp.toPx(), StrokeCap.Round)
            for (i in 0 until stops) {
                val stop = i / (stops - 1f)
                drawCircle(if (stop <= at) c.seal else c.inkFaint, 2.5.dp.toPx(), Offset(x(stop), y))
            }
            drawCircle(c.surface, r, Offset(x(at), y))
            drawCircle(c.seal, r - 1.dp.toPx(), Offset(x(at), y), style = Stroke(2.dp.toPx()))
        }
    }
}

private fun fractionAt(x: Float, width: Float, inset: Float): Float =
    ((x - inset) / (width - 2 * inset).coerceAtLeast(1f)).coerceIn(0f, 1f)

/** "− value +" over [count] positions. [onIndex] gets the new position. */
@Composable
fun Stepper(
    index: Int,
    count: Int,
    onIndex: (Int) -> Unit,
    label: String,
    valueText: String,
    lessLabel: String,
    moreLabel: String,
    modifier: Modifier = Modifier,
) {
    val c = Monet.colors
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        StepButton(Icons.Outlined.Remove, lessLabel, index > 0) { onIndex(index - 1) }
        Text(
            valueText,
            style = Monet.type.title,
            color = c.ink,
            textAlign = TextAlign.Center,
            modifier = Modifier
                .widthIn(min = 40.dp)
                .semantics(mergeDescendants = true) {
                    contentDescription = label
                    stateDescription = valueText
                    progressBarRangeInfo = ProgressBarRangeInfo(index.toFloat(), 0f..(count - 1f), count - 2)
                    setProgress { value ->
                        onIndex(value.roundToInt().coerceIn(0, count - 1))
                        true
                    }
                },
        )
        StepButton(Icons.Outlined.Add, moreLabel, index < count - 1) { onIndex(index + 1) }
    }
}

@Composable
private fun StepButton(icon: ImageVector, description: String, enabled: Boolean, onClick: () -> Unit) {
    val c = Monet.colors
    Box(
        Modifier
            .size(48.dp)
            .clip(CircleShape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.size(28.dp).border(1.dp, c.hairline, CircleShape), contentAlignment = Alignment.Center) {
            Icon(icon, contentDescription = description, tint = if (enabled) c.ink else c.inkFaint, modifier = Modifier.size(18.dp))
        }
    }
}

/** A title on the left and its value or control on the right; the control drops below when both do not fit. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingRow(title: String, modifier: Modifier = Modifier, control: @Composable () -> Unit) {
    FlowRow(
        modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = Spacing.x4, vertical = Spacing.x1),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            title,
            style = Monet.type.body,
            color = Monet.colors.ink,
            modifier = Modifier.align(Alignment.CenterVertically).padding(end = Spacing.x3),
        )
        Box(Modifier.align(Alignment.CenterVertically)) { control() }
    }
}

/** A tappable value that opens a small menu with a check on the current choice. */
@Composable
fun <T> ValueMenu(
    caption: String,
    options: List<T>,
    selected: T,
    text: (T) -> String,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = Monet.colors
    var open by remember { mutableStateOf(false) }
    val value = text(selected)
    Box(modifier) {
        Column(
            Modifier
                .heightIn(min = 48.dp)
                .clip(RoundedCornerShape(Radius.sm))
                .clickable(role = Role.DropdownList) { open = true }
                .semantics(mergeDescendants = true) {
                    contentDescription = caption
                    stateDescription = value
                }
                .padding(horizontal = Spacing.x2, vertical = Spacing.x1),
        ) {
            Text(caption, style = Monet.type.label, color = c.inkMuted)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(value, style = Monet.type.body, color = c.ink)
                Icon(Icons.Outlined.ExpandMore, contentDescription = null, tint = c.inkMuted, modifier = Modifier.size(20.dp))
            }
        }
        DropdownMenu(
            expanded = open,
            onDismissRequest = { open = false },
            containerColor = c.surface,
            tonalElevation = 0.dp,
            shadowElevation = 2.dp,
            border = BorderStroke(1.dp, c.hairline),
        ) {
            options.forEach { option ->
                val isSelected = option == selected
                DropdownMenuItem(
                    text = { Text(text(option), style = Monet.type.body, color = if (isSelected) c.seal else c.ink) },
                    trailingIcon = {
                        if (isSelected) Icon(Icons.Outlined.Check, contentDescription = null, tint = c.seal)
                    },
                    modifier = Modifier.semantics { this.selected = isSelected },
                    onClick = {
                        open = false
                        onSelect(option)
                    },
                )
            }
        }
    }
}

// ---- Previews ---------------------------------------------------------------------------------

@Composable
private fun ControlsSample() {
    Column(Modifier.background(Monet.colors.surface).padding(Spacing.x3), verticalArrangement = Arrangement.spacedBy(Spacing.x2)) {
        SlimSegmentedControl(listOf("Auto", "Select", "Off"), "Select", {}, Modifier.fillMaxWidth(), vertical = largeText()) { option, on ->
            SegmentText(option, on)
        }
        SnapSlider(index = 2, stops = 7, onIndex = {}, label = "Opacity", valueText = "60%")
        SettingRow("Lines per step") { Stepper(1, 6, {}, "Lines per step", "2", "Fewer", "More") }
        SettingRow("Voice") { ValueMenu("Into", listOf("Español"), "Español", { it }, {}) }
    }
}

@Preview(name = "Controls light", widthDp = 320)
@Composable
private fun ControlsLight() = MonetTheme(darkTheme = false) { ControlsSample() }

@Preview(name = "Controls dark", widthDp = 320)
@Composable
private fun ControlsDark() = MonetTheme(darkTheme = true) { ControlsSample() }

@Preview(name = "Controls 200%", widthDp = 320, fontScale = 2f)
@Composable
private fun ControlsLarge() = MonetTheme(darkTheme = false) { ControlsSample() }
