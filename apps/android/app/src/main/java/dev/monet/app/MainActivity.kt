package dev.monet.app

import android.Manifest
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import dev.monet.app.core.auth.AuthState
import dev.monet.app.core.settings.ThemeMode
import dev.monet.app.feature.auth.LoginScreen
import dev.monet.app.feature.auth.LoginViewModel
import dev.monet.app.feature.detail.DetailSheet
import dev.monet.app.feature.home.HomeScreen
import dev.monet.app.feature.home.notebookDueCount
import dev.monet.app.feature.home.MainViewModel
import dev.monet.app.feature.home.Screen
import dev.monet.app.feature.home.IncomingShare
import dev.monet.app.feature.home.incomingShare
import dev.monet.app.feature.home.streamUri
import dev.monet.app.feature.library.uploadFromUri
import dev.monet.app.feature.lens.LensState
import dev.monet.app.feature.lens.canDrawOverlays
import dev.monet.app.feature.lens.needsNotificationPermission
import dev.monet.app.feature.lens.overlaySettingsIntent
import dev.monet.app.feature.lens.startLens
import dev.monet.app.feature.lens.stopLens
import dev.monet.app.feature.library.LibraryRoute
import dev.monet.app.feature.notebook.NotebookRoute
import dev.monet.app.feature.notebook.ReviewRoute
import dev.monet.app.feature.onboarding.OnboardingRoute
import dev.monet.app.feature.reader.ReaderRoute
import dev.monet.app.feature.settings.SettingsActions
import dev.monet.app.feature.settings.SettingsScreen
import dev.monet.app.feature.settings.SettingsViewModel
import dev.monet.app.ui.theme.Monet
import dev.monet.app.ui.theme.MonetTheme
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import androidx.compose.ui.res.stringResource

class MainActivity : ComponentActivity() {
    private val viewModel: MainViewModel by viewModels()

    private val container get() = (application as MonetApp).container

    // The user must approve screen capture every time the lens starts (Android shows its own dialog).
    private val captureConsent =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val data = result.data
            if (result.resultCode == RESULT_OK && data != null) {
                startLens(this, result.resultCode, data)
            } else {
                Toast.makeText(this, R.string.toast_allow_capture, Toast.LENGTH_LONG).show()
            }
        }

    private fun requestCapture() {
        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        captureConsent.launch(manager.createScreenCaptureIntent())
    }

    /** Explains Android's capture prompt once, right before the first time it appears. */
    private fun continueToCapture() {
        lifecycleScope.launch {
            if (container.settingsRepository.settings.first().captureExplained) {
                requestCapture()
            } else {
                viewModel.showCaptureNotice()
            }
        }
    }

    // Notifications are optional: continue to the capture consent whatever the answer is.
    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { continueToCapture() }

    private fun toggleLens() {
        when {
            LensState.state.value.running -> stopLens(this)
            !canDrawOverlays(this) -> {
                Toast.makeText(this, R.string.toast_allow_overlay, Toast.LENGTH_LONG).show()
                startActivity(overlaySettingsIntent(this))
            }
            needsNotificationPermission(this) -> notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            else -> continueToCapture()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val container = container
        // Only the first launch carries the intent; after rotation the ViewModel already has the text.
        if (savedInstanceState == null) handleLaunchIntent(intent)
        // The last result belongs to the account: the ViewModel drops it on a real sign-out transition.
        lifecycleScope.launch {
            container.auth.state.collect(viewModel::onAuthState)
        }
        setContent {
            val settingsViewModel: SettingsViewModel = viewModel(
                factory = viewModelFactory { initializer { SettingsViewModel(container.settingsRepository) } },
            )
            val settings by settingsViewModel.settings.collectAsStateWithLifecycle()
            // null until DataStore has answered, so a returning user never sees the intro flash by.
            val stored by container.settingsRepository.settings.collectAsStateWithLifecycle(initialValue = null)
            val dark = when (settings.themeMode) {
                ThemeMode.SYSTEM -> isSystemInDarkTheme()
                ThemeMode.LIGHT -> false
                ThemeMode.DARK -> true
            }
            DisposableEffect(dark) {
                val style = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT) { dark }
                enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
                onDispose {}
            }
            MonetTheme(darkTheme = dark) {
                val sheetText by viewModel.sheetText.collectAsStateWithLifecycle()
                val sheetAnnotation by viewModel.sheetAnnotation.collectAsStateWithLifecycle()
                val showCaptureNotice by viewModel.captureNotice.collectAsStateWithLifecycle()
                when (val s = stored) {
                    null -> Box(Modifier.fillMaxSize().background(Monet.colors.paper))
                    else -> if (!s.onboardingDone) {
                        OnboardingRoute(
                            targetLang = s.targetLang,
                            onTargetLang = { settingsViewModel.setTargetLang(it) },
                            onTry = viewModel::explain,
                            onFinish = { settingsViewModel.setOnboardingDone(true) },
                        )
                    } else {
                        // Sign-in is required only against the production API. A local dev API
                        // (changed in Settings) accepts the `dev:` token and skips it.
                        val authState by container.auth.state.collectAsStateWithLifecycle(initialValue = AuthState.Loading)
                        val needsLogin = !s.useFakeApi && s.apiBaseUrl == BuildConfig.API_BASE_URL
                        when {
                            needsLogin && authState == AuthState.Loading ->
                                Box(Modifier.fillMaxSize().background(Monet.colors.paper))
                            needsLogin && authState == AuthState.SignedOut -> {
                                val loginViewModel: LoginViewModel = viewModel(
                                    factory = viewModelFactory { initializer { LoginViewModel(container.auth) } },
                                )
                                val login by loginViewModel.state.collectAsStateWithLifecycle()
                                LoginScreen(
                                    state = login,
                                    onEmail = loginViewModel::onEmail,
                                    onPassword = loginViewModel::onPassword,
                                    onSubmit = loginViewModel::submit,
                                )
                            }
                            else -> AppNavigation(settingsViewModel)
                        }
                    }
                }
                sheetText?.let { DetailSheet(text = it, onDismiss = viewModel::dismiss, provided = sheetAnnotation, onLoaded = viewModel.resultReporter()) }
                if (showCaptureNotice) {
                    AlertDialog(
                        onDismissRequest = viewModel::dismissCaptureNotice,
                        containerColor = Monet.colors.surface,
                        title = { Text(stringResource(R.string.capture_notice_title), style = Monet.type.title, color = Monet.colors.ink) },
                        text = {
                            Text(
                                stringResource(R.string.capture_notice_body),
                                style = Monet.type.body,
                                color = Monet.colors.inkMuted,
                            )
                        },
                        confirmButton = {
                            TextButton(onClick = {
                                viewModel.dismissCaptureNotice()
                                settingsViewModel.setCaptureExplained(true)
                                requestCapture()
                            }) { Text(stringResource(R.string.common_continue), style = Monet.type.label, color = Monet.colors.seal) }
                        },
                        dismissButton = {
                            TextButton(onClick = viewModel::dismissCaptureNotice) {
                                Text(stringResource(R.string.common_not_now), style = Monet.type.label, color = Monet.colors.inkMuted)
                            }
                        },
                    )
                }
            }
        }
    }

    @androidx.compose.runtime.Composable
    private fun AppNavigation(settingsViewModel: SettingsViewModel) {
        val settings by settingsViewModel.settings.collectAsStateWithLifecycle()
        val screen by viewModel.screen.collectAsStateWithLifecycle()
        BackHandler(enabled = screen != Screen.Home) { viewModel.back() }
        when (val current = screen) {
            Screen.Home -> {
                val lens by LensState.state.collectAsStateWithLifecycle()
                val lastResult by viewModel.lastResult.collectAsStateWithLifecycle()
                val notebookEntries by container.notebook.entries.collectAsStateWithLifecycle()
                LaunchedEffect(Unit) { container.notebook.load() }
                val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
                var now by androidx.compose.runtime.remember { androidx.compose.runtime.mutableLongStateOf(System.currentTimeMillis()) }
                LaunchedEffect(lifecycleOwner) {
                    lifecycleOwner.lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.RESUMED) {
                        while (true) {
                            now = System.currentTimeMillis()
                            kotlinx.coroutines.delay(60_000)
                        }
                    }
                }
                HomeScreen(
                    onExplain = viewModel::explain,
                    onOpenSettings = { viewModel.open(Screen.Settings) },
                    onOpenLibrary = { viewModel.open(Screen.Library) },
                    onOpenNotebook = { viewModel.open(Screen.Notebook) },
                    lensRunning = lens.running,
                    onToggleLens = ::toggleLens,
                    lastResult = lastResult,
                    onOpenLastResult = viewModel::openLastResult,
                    notebookDue = notebookDueCount(notebookEntries, now),
                )
            }
            Screen.Settings -> SettingsScreen(
                settings = settings,
                signedIn = container.auth.state
                    .collectAsStateWithLifecycle(initialValue = AuthState.Loading).value == AuthState.SignedIn,
                actions = SettingsActions(
                    onSignOut = {
                        // Back to Home first, so the next sign-in does not land inside Settings.
                        viewModel.open(Screen.Home)
                        lifecycleScope.launch { container.auth.signOut() }
                    },
                    onBack = { viewModel.back() },
                    onTargetLang = { settingsViewModel.setTargetLang(it) },
                    onPinyinStyle = { settingsViewModel.setPinyinStyle(it) },
                    onLinesPerStep = { settingsViewModel.setLinesPerStep(it) },
                    onSourceLang = { settingsViewModel.setSourceLang(it) },
                    onOverlayOpacity = { settingsViewModel.setOverlayOpacity(it) },
                    onChipSize = { settingsViewModel.setChipSize(it) },
                    onTtsSpeed = { settingsViewModel.setTtsSpeed(it) },
                    onThemeMode = { settingsViewModel.setThemeMode(it) },
                    onUseFakeApi = { settingsViewModel.setUseFakeApi(it) },
                    onApiBaseUrl = { settingsViewModel.setApiBaseUrl(it) },
                    onAuthToken = { settingsViewModel.setAuthToken(it) },
                    onReplayIntro = {
                        viewModel.open(Screen.Home)
                        settingsViewModel.setOnboardingDone(false)
                    },
                ),
            )
            Screen.Notebook -> NotebookRoute(
                onBack = { viewModel.back() },
                onOpen = viewModel::explainSaved,
                onReview = { viewModel.open(Screen.Review) },
            )
            Screen.Review -> ReviewRoute(onBack = { viewModel.back() })
            Screen.Library -> LibraryRoute(
                onBack = { viewModel.back() },
                onOpen = { viewModel.open(Screen.Reader(it)) },
            )
            is Screen.Reader -> ReaderRoute(
                documentId = current.documentId,
                onBack = { viewModel.back() },
                onExplain = viewModel::explain,
            )
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleLaunchIntent(intent)
    }

    /** Debug builds only: `--es monet.api fake|local` picks the API for this launch. */
    private suspend fun applyDebugApiOverride(intent: Intent) {
        if (!BuildConfig.DEBUG) return
        val override = debugApiOverride(intent.getStringExtra(DEBUG_API_EXTRA)) ?: return
        val repo = container.settingsRepository
        when (override) {
            DebugApiOverride.FAKE -> repo.setUseFakeApi(true)
            DebugApiOverride.LOCAL -> {
                repo.setApiBaseUrl(DEBUG_LOCAL_API_URL)
                repo.setUseFakeApi(false)
            }
        }
    }

    /** Applies the debug API override first, then handles the intent, so a share never uses stale settings. */
    private fun handleLaunchIntent(intent: Intent) {
        lifecycleScope.launch {
            applyDebugApiOverride(intent)
            handleIncoming(intent)
        }
    }

    private fun handleIncoming(intent: Intent) {
        when (val share = intent.incomingShare()) {
            is IncomingShare.Text -> viewModel.explain(share.text)
            is IncomingShare.File -> {
                val uri = intent.streamUri() ?: return
                Toast.makeText(this, R.string.upload_started, Toast.LENGTH_SHORT).show()
                lifecycleScope.launch {
                    val error = uploadFromUri(container.api, container.settingsRepository, contentResolver, uri)
                    if (error == null) viewModel.open(Screen.Library) else Toast.makeText(this@MainActivity, error.resolve(this@MainActivity), Toast.LENGTH_LONG).show()
                }
            }
            IncomingShare.Unsupported ->
                Toast.makeText(this, R.string.upload_unsupported, Toast.LENGTH_LONG).show()
            IncomingShare.Nothing -> Unit
        }
    }
}
