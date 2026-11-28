package dev.monet.app.core.ui

import android.content.Context
import androidx.annotation.PluralsRes
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext

/**
 * User-facing text that is not resolved yet. ViewModels and pure logic return this, so they stay
 * independent of Android resources and the UI picks the language when it draws.
 */
sealed interface UiText {
    /** A string resource; any [UiText] among the args is resolved first. */
    data class Res(@StringRes val id: Int, val args: List<Any> = emptyList()) : UiText

    /** A plurals resource. [count] picks the form; [args] fill the placeholders. */
    data class Quantity(@PluralsRes val id: Int, val count: Int, val args: List<Any> = emptyList()) : UiText

    /** Text that comes from the server or the user and is shown as is. */
    data class Raw(val value: String) : UiText

    fun resolve(context: Context): String = when (this) {
        is Raw -> value
        is Res -> context.getString(id, *resolveArgs(context, args))
        is Quantity -> context.resources.getQuantityString(id, count, *resolveArgs(context, args))
    }
}

private fun resolveArgs(context: Context, args: List<Any>): Array<Any> =
    args.map { if (it is UiText) it.resolve(context) else it }.toTypedArray()

fun uiText(@StringRes id: Int, vararg args: Any): UiText = UiText.Res(id, args.toList())

fun uiPlural(@PluralsRes id: Int, count: Int, vararg args: Any): UiText =
    UiText.Quantity(id, count, if (args.isEmpty()) listOf(count) else args.toList())

@Composable
fun UiText.asString(): String = resolve(LocalContext.current)
