package dev.monet.app.feature.home

import androidx.lifecycle.ViewModel
import dev.monet.app.core.auth.AuthState
import dev.monet.app.core.network.Annotation
import dev.monet.app.core.network.isDegraded
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Top-level destinations. Kept as plain state: the app has four screens and one back stack of depth three. */
sealed interface Screen {
    data object Home : Screen
    data object Settings : Screen
    data object Library : Screen
    data object Notebook : Screen
    data object Review : Screen
    data class Reader(val documentId: String) : Screen
}

/** Where Back goes from here; null means the app should close. */
fun Screen.parent(): Screen? = when (this) {
    Screen.Home -> null
    Screen.Settings, Screen.Library, Screen.Notebook -> Screen.Home
    Screen.Review -> Screen.Notebook
    is Screen.Reader -> Screen.Library
}

/** Holds the current screen and what the Detail sheet is explaining, so both survive rotation. */
class MainViewModel : ViewModel() {
    private val _sheetText = MutableStateFlow<String?>(null)
    val sheetText: StateFlow<String?> = _sheetText.asStateFlow()

    private val _screen = MutableStateFlow<Screen>(Screen.Home)
    val screen: StateFlow<Screen> = _screen.asStateFlow()

    private val _sheetAnnotation = MutableStateFlow<Annotation?>(null)

    /** Set when the sheet shows a stored explanation (from the notebook) instead of fetching one. */
    val sheetAnnotation: StateFlow<Annotation?> = _sheetAnnotation.asStateFlow()

    private val _lastResult = MutableStateFlow<Annotation?>(null)

    /** The latest explanation that finished loading from Home or a share; Home shows it as a card. */
    val lastResult: StateFlow<Annotation?> = _lastResult.asStateFlow()

    /** Called by the sheet when a freshly fetched explanation is ready. Failures never reach here. */
    fun rememberResult(annotation: Annotation) = rememberResult(annotation, epoch)

    /**
     * Stores [annotation] unless the account changed since the request that produced it started
     * ([startedEpoch] is older than the current one), so a late result never shows to the next account.
     */
    fun rememberResult(annotation: Annotation, startedEpoch: Int) {
        // A degraded answer (no translation) never replaces a good last result.
        if (startedEpoch == epoch && !isDegraded(annotation)) _lastResult.value = annotation
    }

    /** A reporter bound to the current account epoch; give it to a request when it starts. */
    fun resultReporter(): (Annotation) -> Unit {
        val started = epoch
        return { rememberResult(it, started) }
    }

    private var epoch = 0
    private var lastAuth: AuthState? = null

    /**
     * Feeds the auth state; clears the last result only on a real SignedIn to SignedOut transition.
     * Lives here (not in the activity) so a replayed state after rotation cannot clear it.
     */
    fun onAuthState(state: AuthState) {
        if (lastAuth == AuthState.SignedIn && state == AuthState.SignedOut) clearLastResult()
        lastAuth = state
    }

    /** Forgets the last result, e.g. when the account signs out. */
    fun clearLastResult() {
        epoch++
        _lastResult.value = null
    }

    /** Reopens the stored last result in the sheet without a network call. */
    fun openLastResult() {
        _lastResult.value?.let(::explainSaved)
    }

    fun explain(raw: CharSequence?) {
        normalizeIncoming(raw)?.let {
            _sheetAnnotation.value = null
            _sheetText.value = it
        }
    }

    fun explainSaved(annotation: Annotation) {
        _sheetAnnotation.value = annotation
        _sheetText.value = annotation.text
    }

    private val _captureNotice = MutableStateFlow(false)
    val captureNotice: StateFlow<Boolean> = _captureNotice.asStateFlow()

    fun showCaptureNotice() { _captureNotice.value = true }
    fun dismissCaptureNotice() { _captureNotice.value = false }

    fun dismiss() {
        _sheetText.value = null
        _sheetAnnotation.value = null
    }

    fun open(screen: Screen) {
        _screen.value = screen
    }

    /** @return true if Back was handled inside the app. */
    fun back(): Boolean {
        val parent = _screen.value.parent() ?: return false
        _screen.value = parent
        return true
    }
}
