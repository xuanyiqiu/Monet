package dev.monet.app.feature.lens

import android.util.Log
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.WindowManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import dev.monet.app.core.network.AnnotateLinesRequest
import dev.monet.app.core.network.AnnotationContext
import dev.monet.app.core.network.ApiException
import dev.monet.app.core.network.Lang
import dev.monet.app.core.network.LineInput
import dev.monet.app.core.network.SourceLang
import dev.monet.app.core.settings.readScrimAlpha
import dev.monet.app.feature.detail.underlineStyle
import dev.monet.app.feature.lens.capture.CaptureHold
import dev.monet.app.feature.lens.capture.CaptureSize
import dev.monet.app.feature.lens.capture.DETACH_WHEN_IDLE
import dev.monet.app.feature.lens.capture.FrameGate
import dev.monet.app.feature.lens.capture.INK_LIGHT_THEME
import dev.monet.app.feature.lens.capture.ReadHistory
import dev.monet.app.feature.lens.capture.ReadingSession
import dev.monet.app.feature.lens.capture.RereadTracker
import dev.monet.app.feature.lens.capture.ReadingUnit
import dev.monet.app.feature.lens.capture.ScreenCapturer
import dev.monet.app.feature.lens.capture.ScreenTextRecognizer
import dev.monet.app.feature.lens.capture.SelRect
import dev.monet.app.feature.lens.capture.buildReadingUnits
import dev.monet.app.feature.lens.capture.cardAlpha
import dev.monet.app.feature.lens.capture.cardAtTop
import dev.monet.app.feature.lens.capture.excludeRegions
import dev.monet.app.feature.lens.capture.dropChrome
import dev.monet.app.feature.lens.capture.groupIntoBlocks
import dev.monet.app.feature.lens.capture.isReadable
import dev.monet.app.feature.lens.capture.matchKey
import dev.monet.app.feature.lens.capture.reanchorIndex
import dev.monet.app.ui.theme.Spacing
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.max
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import dev.monet.app.R
import dev.monet.app.core.ui.UiText
import dev.monet.app.core.ui.uiText

/**
 * Auto mode. Reads the screen into units, walks them a few at a time, highlights the active ones
 * in place and shows their translation in a card at the bottom of the screen. It reads again when
 * the page scrolls ([FrameGate]), re-anchoring on the first unit the user has not read yet.
 *
 * Capture, OCR and grouping run on [Dispatchers.Default]; only window changes happen on Main.
 */
internal class ReadingController(
    private val host: LensHost,
    private val recognizer: ScreenTextRecognizer,
    private val capturer: () -> ScreenCapturer?,
    /** Screen areas covered by the Lens's own controls; text under them is not page content. */
    private val ownRegions: () -> List<SelRect>,
    /** Gets the Lens's controls out of the way of a capture; true when that changed the screen. */
    private val prepareCapture: () -> Boolean,
    /** Re-stacks the bubble above windows added after it, so it stays reachable. */
    private val raiseBubble: () -> Unit,
    private val onOpenDetail: (String) -> Unit,
    private val onNeedCapture: () -> Unit,
) {
    private val gate = FrameGate()
    private val reread = RereadTracker()
    private var hold: CaptureHold? = null
    private val history = ReadHistory()
    private val store = TranslationStore(host::now)
    private var bandView: View? = null
    private var cardView: View? = null
    private var cardParams: WindowManager.LayoutParams? = null
    private var cardIsAtTop = false
    private var cardHeightPx = 0

    private var ui by mutableStateOf<ReadingUiState?>(null)
    private var textScale = 1f
    private var requestedAlpha = DEFAULT_CARD_ALPHA
    private var lang: Pair<Lang, SourceLang>? = null
    private var hidden = false
    private var following = true
    private var readJob: Job? = null
    private var tickJob: Job? = null

    val isReading: Boolean get() = ui != null

    /** While another Lens surface covers the screen (details, selection), page changes are not ours to follow. */
    var paused: Boolean = false
        set(value) {
            field = value
            if (!value) gate.ownChange(host.now())
        }

    /** Starts a fresh pass over what is on screen now. */
    fun start() {
        history.clear()
        following = true
        read(fresh = true)
    }

    fun stop() {
        readJob?.cancel()
        tickJob?.cancel()
        tickJob = null
        capturer()?.onFrame = null
        hold?.release()
        hold = null
        reread.clear()
        removeWindows()
        ui = null
        hidden = false
        LensState.update { it.copy(reading = null) }
    }

    fun step(forward: Boolean) {
        val state = ui ?: return
        ui = state.copy(session = if (forward) state.session.next() else state.session.prev())
        cardView?.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        if (hidden && !reread.pending) setHidden(false)
        publish()
        requestTranslations()
    }

    fun setLinesPerStep(lines: Int) {
        val state = ui ?: return
        if (state.session.linesPerStep == lines) return
        ui = state.copy(session = state.session.withLinesPerStep(lines))
        publish()
        requestTranslations()
    }

    fun applyChipTextScale(scale: Float) {
        textScale = scale
        val state = ui ?: return
        if (state.textScale != scale) ui = state.copy(textScale = scale)
    }

    fun setOverlayOpacity(percent: Int) {
        requestedAlpha = (readScrimAlpha(percent) + 0.05f).coerceAtMost(0.95f)
        val state = ui ?: return
        val alpha = readableAlpha()
        if (state.cardAlpha != alpha) ui = state.copy(cardAlpha = alpha)
    }

    private fun readableAlpha() = cardAlpha(requestedAlpha, INK_LIGHT_THEME)

    /** The Lens moved or resized one of its own controls; that is not the page changing. */
    fun notifyOwnChange() = gate.ownChange(host.now())

    /** Where the card is on screen, so OCR skips its text. */
    fun cardRegion(): List<SelRect> {
        val view = cardView ?: return emptyList()
        if (view.visibility != View.VISIBLE || view.width == 0) return emptyList()
        val location = IntArray(2)
        view.getLocationOnScreen(location)
        return listOf(SelRect(location[0], location[1], location[0] + view.width, location[1] + view.height))
    }

    /** Rotation or a display size change: every position we hold is stale. */
    fun onDisplayChanged() {
        if (!isReading) return
        readJob?.cancel()
        setHidden(true)
        removeWindows()
        host.scope.launch {
            delay(DISPLAY_CHANGE_SETTLE_MS)
            if (isReading) read(fresh = false)
        }
    }

    private class Analysis(val units: List<ReadingUnit>)

    private fun read(fresh: Boolean) {
        val cap = capturer()
        if (cap == null) {
            onNeedCapture()
            return
        }
        cap.onFrame = ::onFrame
        if (hold == null) hold = cap.acquire()
        readJob?.cancel()
        readJob = host.scope.launch {
            val controlsMoved = prepareCapture()
            val overlaysWereVisible = isReading && !hidden
            setHidden(true)
            // Our own windows are part of what gets captured: wait for a frame without them.
            if (controlsMoved || overlaysWereVisible) delay(CLEAR_FRAME_MS)
            // Window geometry is read here, on Main; the heavy part below only does pixel work.
            val regions = ownRegions() + cardRegion()
            val contentTop = host.statusBarPx()
            val navBar = host.navigationBarPx()
            val topBand = contentTop + host.px(TOOLBAR_HEIGHT_DP.dp)
            try {
                val analysis = withContext(Dispatchers.Default) { analyse(cap, regions, contentTop, navBar, topBand) }
                if (analysis == null) {
                    // A device that gives no frame after re-attaching: stop detaching for good.
                    if (DETACH_WHEN_IDLE) cap.keepAttached()
                    if (fresh) host.toast(R.string.lens_toast_capture_failed)
                    reread.done()
                    setHidden(false)
                    releaseCaptureIfIdle()
                    return@launch
                }
                val units = analysis.units
                if (fresh && units.isEmpty()) {
                    host.toast(R.string.lens_toast_no_text)
                    if (isReading) stop() else releaseCaptureIfIdle()
                    return@launch
                }
                val previous = ui
                if (!fresh && previous != null) history.markFrom(previous.session)
                val settings = host.container.settingsRepository.settings.first()
                lang = settings.targetLang to settings.sourceLang
                requestedAlpha = (readScrimAlpha(settings.overlayOpacity) + 0.05f).coerceAtMost(0.95f)
                val index = if (fresh) 0 else reanchorIndex(units, history)
                ui = ReadingUiState(
                    session = ReadingSession(units, settings.linesPerStep, index),
                    translations = emptyMap(),
                    cardAlpha = readableAlpha(),
                    textScale = textScale,
                )
                reread.done()
                ensureBand()
                ensureCard()
                setHidden(false)
                publish()
                requestTranslations()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Reading the screen failed", e)
                if (fresh) host.toast(R.string.lens_toast_read_failed)
                reread.done()
                setHidden(false)
                releaseCaptureIfIdle()
            }
        }
    }

    /** Grab, recognize and group, all off the main thread. Null when no frame arrived in time. */
    private suspend fun analyse(cap: ScreenCapturer, regions: List<SelRect>, contentTop: Int, navBar: Int, topBand: Int): Analysis? {
        val frame = awaitFrame(cap) ?: return null
        try {
            val screen = cap.size
            val mapping = CaptureSize(frame.width, frame.height, screen.screenWidth, screen.screenHeight)
            val lines = dropChrome(excludeRegions(mapping.toScreen(recognizer.recognize(frame)), regions), topBand)
            if (Log.isLoggable(TAG, Log.DEBUG)) lines.forEach { Log.d(TAG, "line [${it.left},${it.top} ${it.right},${it.bottom}] ${it.text}") }
            val contentBottom = screen.screenHeight - navBar
            // System bars are not page content, and neither are address bars or bare counters.
            val units = buildReadingUnits(
                groupIntoBlocks(lines, pageWidth = screen.screenWidth)
                    .filter { it.top >= contentTop && it.bottom <= contentBottom && isReadable(it.text) },
            )
            return Analysis(units)
        } finally {
            // recognize() has returned, so ML Kit is done with the bitmap.
            frame.recycle()
        }
    }

    private suspend fun awaitFrame(cap: ScreenCapturer): android.graphics.Bitmap? {
        repeat(FRAME_ATTEMPTS) {
            cap.grabFrame()?.let { return it }
            delay(FRAME_RETRY_MS)
        }
        return null
    }

    /** Stops mirroring the screen when nothing is reading (the select mode has its own hold). */
    private fun releaseCaptureIfIdle() {
        if (ui == null) {
            hold?.release()
            hold = null
        }
    }

    // ---- Following the page ----------------------------------------------------------------

    /** Runs on the capture thread for every frame. */
    private fun onFrame(signature: ByteArray) {
        val event = gate.onFrame(signature, host.now())
        if (event == FrameGate.Event.MOVING) host.scope.launch { onMoving() }
    }

    private fun onMoving() {
        if (paused || !following || !isReading) return
        // The highlight sits where the text used to be; take it away until the page is still again.
        readJob?.cancel()
        reread.onMoving()
        setHidden(true)
        armSettleTimer()
    }

    /** Runs only while the page is moving: polls until it settles or proves restless, then ends. */
    private fun armSettleTimer() {
        if (tickJob?.isActive == true) return
        tickJob = host.scope.launch {
            while (isActive && reread.needsTimer(gate)) {
                delay(TICK_MS)
                val event = reread.nextEvent(gate, host.now())
                if (event == FrameGate.Event.NONE) continue
                if (paused || !following || !isReading) {
                    reread.clear()
                    break
                }
                if (event == FrameGate.Event.RESTLESS) {
                    following = false
                    host.toast(R.string.lens_toast_restless)
                }
                read(fresh = false)
                break
            }
        }
    }

    // ---- Windows ---------------------------------------------------------------------------

    private fun setHidden(value: Boolean) {
        hidden = value
        val visibility = if (value) View.GONE else View.VISIBLE
        bandView?.visibility = visibility
        cardView?.visibility = visibility
    }

    private fun removeWindows() {
        host.remove(bandView)
        bandView = null
        host.remove(cardView)
        cardView = null
        cardParams = null
        cardHeightPx = 0
        cardIsAtTop = false
    }

    /**
     * Keeps the pill, the highlight and the card in sync with the session. Windows are touched only
     * when their content changed.
     */
    private fun publish() {
        val state = ui ?: return
        val progress = state.session.let { ReadingProgress(it.label, it.hasPrev, it.hasNext) }
        LensState.update { it.copy(reading = progress) }
        val pair = lang
        val translations = state.session.active.associate { unit ->
            unit.id to ((pair?.let { store.get(unit.text, it.first, it.second) }) ?: ChipText.Loading)
        }
        var changed = false
        if (translations != state.translations) {
            ui = state.copy(translations = translations)
            changed = true
        }
        if (placeCard()) changed = true
        // The highlight and the card are in the next frames; that is not the page changing.
        // While a reread is pending the page is still being followed: do not disturb the gate.
        if (changed && !reread.pending) gate.ownChange(host.now())
    }

    private fun ensureBand() {
        if (bandView != null) return
        val (width, height) = host.displaySize()
        val band = host.composeView(followAppTheme = false) { ui?.let { ReadingBand(it) } }
        bandView = band
        host.add(band, host.params(width, height, touchable = false))
        raiseBubble()
    }

    private fun ensureCard() {
        if (cardView != null) return
        val (width, height) = host.displaySize()
        val margin = host.px(Margin)
        val maxHeightDp = (height * CARD_MAX_HEIGHT_FRACTION / host.service.resources.displayMetrics.density).dp
        val actions = ReadingCardActions(
            onPrevious = { step(forward = false) },
            onNext = { step(forward = true) },
            onClose = { stop() },
            onOpenDetail = onOpenDetail,
            onRetry = ::retry,
        )
        lateinit var view: View
        view = host.composeView(followAppTheme = false) {
            ui?.let { state ->
                ReadingCard(
                    state = state,
                    actions = actions,
                    maxHeight = maxHeightDp,
                    onHeight = { h ->
                        if (h != cardHeightPx) {
                            cardHeightPx = h
                            // Not inside the layout pass that reported it.
                            view.post { if (cardView === view && placeCard() && !reread.pending) gate.ownChange(host.now()) }
                        }
                    },
                )
            }
        }
        if (hidden) view.visibility = View.GONE
        val params = host.params(
            width - 2 * margin,
            WindowManager.LayoutParams.WRAP_CONTENT,
            x = margin,
            y = host.navigationBarPx() + margin,
            gravity = Gravity.BOTTOM or Gravity.START,
        )
        cardView = view
        cardParams = params
        cardIsAtTop = false
        host.add(view, params)
        raiseBubble()
    }

    /**
     * Puts the card at the bottom, or at the top when the highlighted text would be under it.
     * Returns true when the window moved.
     */
    private fun placeCard(): Boolean {
        val view = cardView ?: return false
        val params = cardParams ?: return false
        val active = ui?.session?.active.orEmpty()
        val (_, height) = host.displaySize()
        val margin = host.px(Margin)
        val navBar = host.navigationBarPx()
        val atTop = if (active.isEmpty()) {
            false
        } else {
            val bounds = SelRect(active.minOf { it.bounds.left }, active.minOf { it.bounds.top }, active.maxOf { it.bounds.right }, active.maxOf { it.bounds.bottom })
            val reserve = max(cardHeightPx, host.px(CARD_MIN_RESERVE)) + navBar + margin
            cardAtTop(bounds, height, reserve)
        }
        if (atTop == cardIsAtTop) return false
        cardIsAtTop = atTop
        params.gravity = (if (atTop) Gravity.TOP else Gravity.BOTTOM) or Gravity.START
        params.y = (if (atTop) host.statusBarPx() else navBar) + margin
        host.update(view, params)
        return true
    }

    // ---- Translations ----------------------------------------------------------------------

    /** The card's "Try again": forget what failed on screen and ask for it now. */
    private fun retry() {
        val state = ui ?: return
        val pair = lang ?: return
        state.session.active.forEach { store.forget(it.text, pair.first, pair.second) }
        publish()
        requestTranslations()
    }

    /**
     * One batched request for the whole page, in reading order from the active step on, so the
     * active lines arrive first and Next is instant. Lines already loading, translated, or failed
     * within the last 30 s are skipped.
     */
    private fun requestTranslations() {
        if (ui == null) return
        host.scope.launch {
            val settings = host.container.settingsRepository.settings.first()
            val target = settings.targetLang
            val source = settings.sourceLang
            lang = target to source
            val session = ui?.session ?: return@launch
            val ordered = session.units.drop(session.index) + session.units.take(session.index)
            val wanted = ordered
                .filter { store.needsRequest(it.text, target, source) }
                .distinctBy { matchKey(it.text) }
                .take(MAX_LINES)
            if (wanted.isEmpty()) {
                publish()
                return@launch
            }
            wanted.forEach { store.put(it.text, target, source, ChipText.Loading) }
            publish()
            try {
                val response = host.container.api.annotateLines(
                    AnnotateLinesRequest(
                        lines = wanted.map { LineInput(it.id, it.text.take(MAX_LINE_CHARS)) },
                        targetLang = target,
                        sourceLang = source,
                        context = AnnotationContext(
                            surrounding = session.units.joinToString(" ") { it.text }.take(MAX_CONTEXT_CHARS),
                            app = SCREEN_OCR_HINT,
                        ),
                    ),
                )
                val byId = wanted.associateBy { it.id }
                response.lines.forEach { line ->
                    val unit = byId[line.id] ?: return@forEach
                    store.put(
                        unit.text, target, source,
                        if (line.translation.isBlank()) {
                            ChipText.Unavailable(null)
                        } else {
                            ChipText.Text(line.translation, line.expressions.firstOrNull()?.kind?.underlineStyle())
                        },
                    )
                }
                // Anything the server skipped must not stay "loading" forever.
                wanted.forEach { if (store.get(it.text, target, source) == ChipText.Loading) store.put(it.text, target, source, ChipText.Unavailable(null)) }
            } catch (e: CancellationException) {
                wanted.forEach { if (store.get(it.text, target, source) == ChipText.Loading) store.forget(it.text, target, source) }
                throw e
            } catch (e: ApiException) {
                val note = if (e.isOffline) uiText(R.string.common_unreachable) else e.problem?.title?.let { UiText.Raw(it) }
                wanted.forEach { store.put(it.text, target, source, ChipText.Unavailable(note)) }
            } catch (e: Exception) {
                Log.e(TAG, "Translating the screen failed", e)
                wanted.forEach { store.put(it.text, target, source, ChipText.Unavailable(null)) }
            }
            publish()
        }
    }

    private companion object {
        const val TAG = "MonetLens"
        const val TICK_MS = 100L
        const val CLEAR_FRAME_MS = 200L
        // After re-attaching an idle display the first frame can take a moment.
        const val FRAME_ATTEMPTS = 14
        const val FRAME_RETRY_MS = 100L
        const val DISPLAY_CHANGE_SETTLE_MS = 600L
        const val MAX_LINES = 40
        const val TOOLBAR_HEIGHT_DP = 56
        const val MAX_LINE_CHARS = 500
        const val MAX_CONTEXT_CHARS = 1_800
        const val DEFAULT_CARD_ALPHA = 0.9f
        const val CARD_MAX_HEIGHT_FRACTION = 0.35f

        /** Tells the API the text was read off the screen, so it can allow for OCR slips. */
        const val SCREEN_OCR_HINT = "screen-ocr"
        val Margin = Spacing.x3

        /** Card height assumed before it has been measured. */
        val CARD_MIN_RESERVE = 120.dp
    }
}
