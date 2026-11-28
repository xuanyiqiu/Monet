package dev.monet.app.core.ui

import dev.monet.app.R
import dev.monet.app.core.network.ApiException

/**
 * User-facing text for a failed API call: "can't reach the server" when offline, otherwise the
 * server's own detail (or title) when it sent one, otherwise [fallback].
 */
fun ApiException.userText(fallback: UiText, useDetail: Boolean = true): UiText = when {
    isOffline -> uiText(R.string.common_unreachable)
    else -> (if (useDetail) problem?.detail ?: problem?.title else problem?.title)
        ?.let { UiText.Raw(it) } ?: fallback
}
