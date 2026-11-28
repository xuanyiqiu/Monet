package dev.monet.app.ui.components

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.monet.app.R
import dev.monet.app.ui.theme.Monet
import dev.monet.app.ui.theme.Radius
import dev.monet.app.ui.theme.Spacing

/** Title + back, the same on every pushed screen. [trailing] sits at the end of the row. */
@Composable
fun ScreenTopBar(
    title: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    trailing: @Composable () -> Unit = {},
) {
    val c = Monet.colors
    Row(
        modifier.fillMaxWidth().padding(vertical = Spacing.x2),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onBack) {
            Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = stringResource(R.string.common_back), tint = c.ink)
        }
        Text(
            title,
            style = Monet.type.title,
            color = c.ink,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        trailing()
    }
}

/** Small-caps style label that titles a group of controls or a card. */
@Composable
fun SectionLabel(text: String, modifier: Modifier = Modifier) {
    Text(text, style = Monet.type.label, color = Monet.colors.inkMuted, modifier = modifier)
}

/** The primary action: filled seal, 8dp radius, at least 48dp tall. */
@Composable
fun PrimaryButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    val c = Monet.colors
    Button(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(Radius.sm),
        colors = ButtonDefaults.buttonColors(
            containerColor = c.seal,
            contentColor = c.paper,
            disabledContainerColor = c.surfaceSunken,
            disabledContentColor = c.inkFaint,
        ),
        modifier = modifier.heightIn(min = 48.dp),
    ) {
        Text(text, style = Monet.type.label)
    }
}

/** One sentence and one action, no illustration. */
@Composable
fun EmptyState(text: String, actionLabel: String, onAction: () -> Unit, modifier: Modifier = Modifier) {
    Column(
        modifier.fillMaxWidth().padding(top = Spacing.x8),
        verticalArrangement = Arrangement.spacedBy(Spacing.x4),
    ) {
        Text(text, style = Monet.type.body, color = Monet.colors.inkMuted)
        PrimaryButton(actionLabel, onAction, Modifier.fillMaxWidth())
    }
}

/** One sentence and a Retry. */
@Composable
fun ErrorNotice(text: String, onRetry: () -> Unit, modifier: Modifier = Modifier) {
    val c = Monet.colors
    Column(modifier.fillMaxWidth().padding(vertical = Spacing.x4), verticalArrangement = Arrangement.spacedBy(Spacing.x1)) {
        Text(text, style = Monet.type.body, color = c.danger)
        TextButton(onClick = onRetry, modifier = Modifier.heightIn(min = 48.dp)) {
            Text(stringResource(R.string.common_try_again), style = Monet.type.label, color = c.seal)
        }
    }
}

/** Pulsing placeholder rows (alpha only: no shimmer sweep, no gradient). */
@Composable
fun SkeletonRows(modifier: Modifier = Modifier, rows: Int = 4) {
    val c = Monet.colors
    val pulse by rememberInfiniteTransition(label = "skeleton").animateFloat(
        initialValue = 0.5f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(700), RepeatMode.Reverse),
        label = "alpha",
    )
    val loading = stringResource(R.string.common_loading)
    Column(
        modifier
            .fillMaxWidth()
            .padding(vertical = Spacing.x4)
            .alpha(pulse)
            .semantics { contentDescription = loading },
        verticalArrangement = Arrangement.spacedBy(Spacing.x4),
    ) {
        repeat(rows) {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.x2)) {
                Box(Modifier.fillMaxWidth(0.7f).height(16.dp).background(c.surfaceSunken, RoundedCornerShape(Radius.xs)))
                Box(Modifier.fillMaxWidth(0.45f).height(12.dp).background(c.surfaceSunken, RoundedCornerShape(Radius.xs)))
            }
        }
    }
}
