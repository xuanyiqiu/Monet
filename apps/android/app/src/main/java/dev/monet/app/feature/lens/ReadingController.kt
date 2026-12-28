package dev.monet.app.feature.lens

import android.util.Log
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.WindowManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import dev.monet.app.BuildConfig
import dev.monet.app.core.network.Lang
import dev.monet.app.core.settings.PinyinStyle
import dev.monet.app.core.settings.Settings
import dev.monet.app.core.settings.TtsSpeed
import dev.monet.app.feature.detail.Speaker
import dev.monet.app.feature.lens.capture.CardSlot
import dev.monet.app.feature.lens.capture.openCardSlot
import dev.monet.app.feature.lens.capture.highlightOf
import dev.monet.app.core.settings.readScrimAlpha
import dev.monet.app.feature.lens.capture.CaptureHold
import dev.monet.app.feature.lens.capture.FRAME_LIMIT_NANOS
import dev.monet.app.feature.lens.capture.FrameChoice
import dev.monet.app.feature.lens.capture.chooseFrame
import dev.monet.app.feature.lens.capture.CaptureSize
import dev.monet.app.feature.lens.capture.DETACH_WHEN_IDLE
import dev.monet.app.feature.lens.capture.FrameGate
import dev.monet.app.feature.lens.capture.INK_LIGHT_THEME
import dev.monet.app.feature.lens.capture.ReadHistory
import dev.monet.app.feature.lens.capture.ReadingSession
import dev.monet.app.feature.lens.capture.RereadTracker
import dev.monet.app.feature.lens.capture.ReadingUnit
import dev.monet.app.feature.lens.capture.ReusePlan
import dev.monet.app.feature.lens.capture.ScreenLine
import dev.monet.app.feature.lens.capture.ScreenReader
import dev.monet.app.feature.lens.capture.TextBlock
import dev.monet.app.feature.lens.capture.appendUnits
import dev.monet.app.feature.lens.capture.closedBlocks
import dev.monet.app.feature.lens.capture.contentStrip
import dev.monet.app.feature.lens.capture.profileOf
import dev.monet.app.feature.lens.capture.toCapture
import dev.monet.app.feature.lens.capture.ScreenCapturer
import dev.monet.app.feature.lens.capture.ScreenTextRecognizer
import dev.monet.app.feature.lens.capture.SelRect
import dev.monet.app.feature.lens.capture.buildReadingUnits
import dev.monet.app.feature.lens.capture.cardAlpha
import dev.monet.app.feature.lens.capture.cardAtTop
import dev.monet.app.feature.lens.capture.excludeRegions
import dev.monet.app.feature.lens.capture.firstStripStart
import dev.monet.app.feature.lens.capture.dropChrome
import dev.monet.app.feature.lens.capture.groupIntoBlocks
import dev.monet.app.feature.lens.capture.interfaceUnitIds
import dev.monet.app.feature.lens.capture.isReadable
import dev.monet.app.feature.lens.capture.keptStep
import dev.monet.app.feature.lens.capture.keepHidden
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
import kotlinx.coroutines.withTimeoutOrNull
import dev.monet.app.R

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
    /** The same, but already right just after a control moved; for following the page. */
    private val ownZones: () -> List<SelRect>,
    /** Gets the Lens's controls out of the way of a capture; true when that changed the screen. */
    private val prepareCapture: () -> Boolean,
    /** The bubble's window, which stays drawn while ours are hidden. */
    private val bubble: () -> View?,
    /** Re-stacks the bubble above windows added after it, so it stays reachable. */
    private val raiseBubble: () -> Unit,
    private val onOpenDetail: (String) -> Unit,
    private val onNeedCapture: () -> Unit,
) {
    private val gate = FrameGate()
    private val reread = RereadTracker()
    private var hold: CaptureHold? = null
    private val history = ReadHistory()
    private val reader = ScreenReader()
    /** The session holds only the top of the screen so far; the rest is still being recognized. */
    private var partial = false
    private val translator = LineTranslator(
        scope = host.scope,
        index = host.container.lineIndex,
        api = host.container.api,
        support = host.container.streamSupport,
        clock = host::now,
        activeUnits = { ui?.session?.active.orEmpty() },
        onChanged = ::publish,
        onError = { Log.e(TAG, "Translating the screen failed: $it") },
    )
    private var bandView: View? = null
    private var cardView: View? = null
    private var cardParams: WindowManager.LayoutParams? = null
    private var cardIsAtTop by mutableStateOf(false)
    /** The height of the card with the details closed, the one its placement goes by. */
    private var closedCardHeightPx = 0

    private var ui by mutableStateOf<ReadingUiState?>(null)
    private var textScale = 1f
    /** The card's word details: read with each new page, changed only by the card's own button. */
    private var detailsOpen = false
    private var pinyinStyle = PinyinStyle.TONE_COLORS
    private var ttsSpeed = TtsSpeed.NORMAL
    /** Made when details first open (the engine takes a moment), released with the reading. */
    private var speaker: Speaker? = null
    private var cardMaxPx by mutableIntStateOf(0)
    private var requestedAlpha = DEFAULT_CARD_ALPHA
    private var lang: LineLang? = null
    private var hidden = false
    private var following = true
    private var readJob: Job? = null
    /** A second read owed after one that could not be sure of its frame. */
    private var rereadJob: Job? = null
    private var tickJob: Job? = null
    private var recheckJob: Job? = null

    init {
        host.scope.launch {
            host.container.settingsRepository.settings.collect { settings ->
                ttsSpeed = settings.ttsSpeed
                speaker?.speed = ttsSpeed
                pinyinStyle = settings.pinyinStyle
                ui?.let { if (it.pinyinStyle != pinyinStyle) ui = it.copy(pinyinStyle = pinyinStyle) }
            }
        }
    }

    val isReading: Boolean get() = ui != null

    /** While another Lens surface covers the screen (details, selection), page changes are not ours to follow. */
    var paused: Boolean = false
        set(value) {
            field = value
            if (!value) {
                gate.resume(host.now())
                recheckLater()
            }
        }

    /** Starts a fresh pass over what is on screen now. */
    fun start() {
        history.clear()
        reader.forget()
        following = true
        read(fresh = true)
    }

    fun stop() {
        readJob?.cancel()
        rereadJob?.cancel()
        translator.cancelAll()
        tickJob?.cancel()
        tickJob = null
        recheckJob?.cancel()
        capturer()?.onFrame = null
        hold?.release()
        hold = null
        reread.clear()
        reader.forget()
        gate.reset()
        partial = false
        removeWindows()
        speaker?.shutdown()
        speaker = null
        ui = null
        hidden = false
        LensState.update { it.copy(reading = null) }
    }

    fun step(forward: Boolean) {
        val state = ui ?: return
        ui = state.copy(session = if (forward) state.session.next() else state.session.prev())
        cardView?.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        // Not under a read: the card would be in the frame it is about to take.
        if (hidden && !reread.pending && readJob?.isActive != true) setHidden(false)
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
    fun notifyOwnChange() = syncGate()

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
        reader.forget()
        setHidden(true)
        removeWindows()
        host.scope.launch {
            delay(DISPLAY_CHANGE_SETTLE_MS)
            if (isReading) read(fresh = false)
        }
    }

    private class Analysis(val units: List<ReadingUnit>)

    /** Numbers for the one log line per read; no text in it. */
    private class ReadStats {
        val startedAt = System.nanoTime()
        var mode = "none"
        var dy: Int? = null
        var reused = 0
        var rows = 0
        var ocrNanos = 0L
        var profileMs = 0L
        var planMs = 0L
        var why: String? = null
        var shownMs: Long? = null

        fun elapsedMs() = (System.nanoTime() - startedAt) / 1_000_000

        fun shown() {
            if (shownMs == null) shownMs = elapsedMs()
        }

        override fun toString() =
            "read mode=$mode why=${why ?: "-"} dy=${dy ?: "-"} reused=$reused rows=$rows profile=${profileMs}ms plan=${planMs}ms " +
                "ocr=${ocrNanos / 1_000_000}ms card=${shownMs?.let { "${it}ms" } ?: "-"}"
    }

    /** [retryDoubtful]: read once more if this one cannot get a frame it is sure of. */
    private fun read(fresh: Boolean, retryDoubtful: Boolean = true) {
        val cap = capturer()
        if (cap == null) {
            onNeedCapture()
            return
        }
        cap.onFrame = ::onFrame
        if (hold == null) hold = cap.acquire()
        readJob?.cancel()
        rereadJob?.cancel()
        readJob = host.scope.launch {
            val stats = ReadStats()
            // Where our windows are before they are put away.
            val before = ownZones() + cardRegion()
            val requestedAt = System.nanoTime()
            val controlsMoved = prepareCapture()
            val overlaysWereVisible = isReading && !hidden
            setHidden(true)
            // Our own windows are part of what gets captured: wait for a frame without them.
            val doubtful = (controlsMoved || overlaysWereVisible) && !awaitCleanFrame(cap, requestedAt)
            // Window geometry is read here, on Main; the heavy part below only does pixel work.
            // Without a frame known to be clean, whatever is where they were is not page content.
            val regions = ownRegions() + cardRegion() + if (doubtful) before else emptyList()
            val contentTop = host.statusBarPx()
            val navBar = host.navigationBarPx()
            val topBand = contentTop + host.px(TOOLBAR_HEIGHT_DP.dp)
            // What the user had read on the previous page, recorded once, before the first new units show.
            var marked = false
            fun markPrevious() {
                val previous = ui
                if (fresh || marked || previous == null) return
                marked = true
                // The end of a half-read screen is not the bottom of the page.
                if (partial) history.mark(previous.session.read) else history.markFrom(previous.session)
            }
            var shownEarly = false
            try {
                val analysis = withContext(Dispatchers.Default) {
                    analyse(cap, regions, contentTop, navBar, topBand, stats) { units, knownTexts, probe ->
                        withContext(Dispatchers.Main.immediate) {
                            markPrevious()
                            // A doubtful read of a still page is shown whole, with what it could not see.
                            val wait = doubtful && !fresh && stats.dy == 0 && ui != null
                            val would = !wait && !shownEarly && show(units, fresh, complete = false, dy = stats.dy, knownTexts = knownTexts, probe = probe)
                            if (would && !probe) {
                                shownEarly = true
                                stats.shown()
                            }
                            would
                        }
                    }
                }
                if (analysis == null) {
                    // A device that gives no frame after re-attaching: stop detaching for good.
                    if (DETACH_WHEN_IDLE) cap.keepAttached()
                    if (fresh) host.toast(R.string.lens_toast_capture_failed)
                    reread.done()
                    setHidden(false)
                    releaseCaptureIfIdle()
                    return@launch
                }
                // A page that did not scroll loses nothing to the areas this read could not trust.
                val previous = ui
                val units = if (doubtful && !fresh && stats.dy == 0 && previous != null) {
                    keepHidden(previous.session.units, analysis.units, before)
                } else {
                    analysis.units
                }
                if (shownEarly) {
                    append(units)
                    if (doubtful && retryDoubtful) rereadSoon()
                    return@launch
                }
                if (fresh && units.isEmpty()) {
                    host.toast(R.string.lens_toast_no_text)
                    if (isReading) stop() else releaseCaptureIfIdle()
                    return@launch
                }
                markPrevious()
                show(units, fresh, complete = true, dy = stats.dy)
                stats.shown()
                if (doubtful && retryDoubtful) rereadSoon()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Reading the screen failed", e)
                if (fresh) host.toast(R.string.lens_toast_read_failed)
                reread.done()
                setHidden(false)
                releaseCaptureIfIdle()
            } finally {
                if (Log.isLoggable(TAG, Log.DEBUG)) Log.d(TAG, stats.toString())
            }
        }
    }

    /** Waits for a frame composed after our windows were put away; false if none came in time. */
    private suspend fun awaitCleanFrame(cap: ScreenCapturer, requestedAt: Long): Boolean {
        val drawnAt = withTimeoutOrNull(FRAME_LIMIT_NANOS / 1_000_000) { awaitWindowsDrawn(bubble()) }
        while (true) {
            when (chooseFrame(drawnAt, cap.frameAtNanos, System.nanoTime(), requestedAt)) {
                FrameChoice.CLEAN -> return true
                FrameChoice.DOUBTFUL -> return false
                FrameChoice.WAIT -> delay(FRAME_POLL_MS)
            }
        }
    }

    /** What was left out for being under our windows is looked at once more. */
    private fun rereadSoon() {
        rereadJob = host.scope.launch {
            delay(RECHECK_MS)
            if (isReading && !paused && following && !reread.pending) read(fresh = false, retryDoubtful = false)
        }
    }

    /**
     * Puts a freshly read page on screen. With [complete] false these are only the units at the top,
     * shown only when the band can safely start on them (see [firstStripStart], which also takes
     * [knownTexts]). Returns whether they were shown, or with [probe] whether they would be.
     */
    private suspend fun show(
        units: List<ReadingUnit>,
        fresh: Boolean,
        complete: Boolean,
        /** Rows the page moved since the last read, when that is known. */
        dy: Int?,
        knownTexts: List<String> = emptyList(),
        probe: Boolean = false,
    ): Boolean {
        val settings = host.container.settingsRepository.settings.first()
        val target = settings.targetLang
        val source = settings.sourceLang
        // A fresh pass has an empty history, so it starts on the first unit that is not interface text.
        // A page that did not scroll (the bubble moved, say) keeps its step.
        val previous = if (fresh || (dy != null && dy != 0)) null else ui?.session?.active?.firstOrNull()
        val kept = previous?.let { keptStep(it, units) }
        val index = if (complete) {
            kept ?: reanchorIndex(units, history, interfaceUnitIds(units, target, source))
        } else if (previous != null && (kept != null || dy == 0)) {
            // Wait for the rest of the screen rather than start somewhere else.
            kept?.takeIf { units.size - it >= settings.linesPerStep } ?: return false
        } else {
            firstStripStart(units, knownTexts, history, settings.linesPerStep, target, source) ?: return false
        }
        if (probe) return true
        val shownIn = lineLang(settings)
        // Lines already known are on the card from the start.
        translator.prepare(units, shownIn)
        lang = shownIn
        requestedAlpha = (readScrimAlpha(settings.overlayOpacity) + 0.05f).coerceAtMost(0.95f)
        partial = !complete
        detailsOpen = settings.cardDetails
        pinyinStyle = settings.pinyinStyle
        ttsSpeed = settings.ttsSpeed
        if (detailsOpen) ensureSpeaker()
        ui = ReadingUiState(
            session = ReadingSession(units, settings.linesPerStep, index),
            translations = emptyMap(),
            cardAlpha = readableAlpha(),
            textScale = textScale,
            detailsOpen = detailsOpen,
            pinyinStyle = pinyinStyle,
        )
        reread.done()
        ensureBand()
        ensureCard()
        setHidden(false)
        publish()
        requestTranslations()
        // The page moved before there was anything to hide, so that movement was not followed: the
        // gate would wait for it for ever. Follow it now.
        if (gate.isMoving) onMoving()
        return true
    }

    /** The rest of the screen arrived: it goes after what is shown, without moving the user. */
    private fun append(units: List<ReadingUnit>) {
        val state = ui ?: return
        partial = false
        ui = state.copy(session = state.session.copy(units = appendUnits(state.session.units, units)))
        publish()
        requestTranslations()
    }

    /**
     * Grab, recognize and group, all off the main thread. Null when no frame arrived in time.
     * [onTopUnits] gets the units at the top of the screen that are already certain before the rest
     * is recognized, from the same frame, so our own windows are never in it.
     */
    private suspend fun analyse(
        cap: ScreenCapturer,
        regions: List<SelRect>,
        contentTop: Int,
        navBar: Int,
        topBand: Int,
        stats: ReadStats,
        onTopUnits: suspend (units: List<ReadingUnit>, knownTexts: List<String>, probe: Boolean) -> Boolean,
    ): Analysis? {
        val frame = awaitFrame(cap) ?: return null
        try {
            val screen = cap.size
            val mapping = CaptureSize(frame.width, frame.height, screen.screenWidth, screen.screenHeight)
            val contentBottom = screen.screenHeight - navBar

            fun blocksOf(captured: List<ScreenLine>) = groupIntoBlocks(
                dropChrome(excludeRegions(mapping.toScreen(captured), regions), topBand),
                pageWidth = screen.screenWidth,
            )

            // System bars are not page content, and neither are address bars or bare counters.
            fun unitsOf(blocks: List<TextBlock>) = buildReadingUnits(
                blocks.filter { it.top >= contentTop && it.bottom <= contentBottom && isReadable(it.text) },
            )

            val profileStarted = System.nanoTime()
            val profile = profileOf(frame)
            stats.profileMs = (System.nanoTime() - profileStarted) / 1_000_000
            gate.expect(FrameGate.signatureOf(profile))
            val result = reader.read(
                profile = profile,
                area = contentStrip(mapping, contentTop, contentBottom),
                mask = toCapture(mapping, regions),
                recognize = { strips ->
                    val from = System.nanoTime()
                    recognizer.recognizeRows(frame, strips).also { stats.ocrNanos += System.nanoTime() - from }
                },
                early = { lines, known, probe ->
                    val blocks = blocksOf(lines)
                    val units = unitsOf(closedBlocks(blocks, (known * mapping.scaleY).toInt()))
                    // Held-back blocks are not shown yet, but they count towards what script the page is in.
                    units.isNotEmpty() && onTopUnits(units, blocks.map { it.text }, probe)
                },
                onPlan = { plan, millis ->
                    stats.planMs = millis
                    when (plan) {
                        is ReusePlan.Full -> {
                            stats.mode = "full"
                            stats.why = plan.reason
                        }
                        is ReusePlan.Partial -> {
                            stats.mode = "reuse"
                            stats.dy = plan.dy
                            stats.reused = plan.reused.size
                            stats.rows = plan.strips.sumOf { it.height }
                        }
                    }
                },
            )
            stats.rows = result.rows
            // The screen's text: never in a build people use.
            if (BuildConfig.DEBUG && Log.isLoggable(TAG, Log.DEBUG)) {
                mapping.toScreen(result.lines).forEach { Log.d(TAG, "line [${it.left},${it.top} ${it.right},${it.bottom}] ${it.text}") }
            }
            return Analysis(unitsOf(blocksOf(result.lines)))
        } finally {
            // Every recognize() has returned, so ML Kit is done with the bitmap.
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

    // ---- Word details ----------------------------------------------------------------------

    /** Shows or hides what each word means. Everything shown is already here: nothing is asked for. */
    private fun toggleDetails() {
        val state = ui ?: return
        detailsOpen = !state.detailsOpen
        ui = state.copy(detailsOpen = detailsOpen)
        if (detailsOpen) ensureSpeaker()
        // The gate learns the card's new reach before the card grows into it.
        placeCard()
        syncGate()
        host.scope.launch { host.container.settingsRepository.setCardDetails(detailsOpen) }
    }

    private fun ensureSpeaker(): Speaker = speaker ?: Speaker(host.service).also {
        it.speed = ttsSpeed
        speaker = it
    }

    private fun speak(word: String, lang: Lang) {
        if (!ensureSpeaker().speak(word, lang, slow = false)) host.toast(R.string.detail_no_voice)
    }

    // ---- Windows ---------------------------------------------------------------------------

    private fun setHidden(value: Boolean) {
        hidden = value
        val visibility = if (value) View.GONE else View.VISIBLE
        bandView?.visibility = visibility
        cardView?.visibility = visibility
        syncGate()
    }

    private fun removeWindows() {
        host.remove(bandView)
        bandView = null
        host.remove(cardView)
        cardView = null
        cardParams = null
        closedCardHeightPx = 0
        cardIsAtTop = false
        syncGate()
    }

    /**
     * Tells the gate what of the screen is ours just now, so that it can keep watching the rest. The
     * card counts with the whole area it may grow into: its text changing then never matters.
     */
    private fun syncGate() {
        val (width, height) = host.displaySize()
        val covered = ownZones().toMutableList()
        val highlighted = mutableListOf<SelRect>()
        if (cardView != null && !hidden) {
            val reach = cardMaxPx + 2 * host.px(Margin)
            covered += if (cardIsAtTop) {
                SelRect(0, 0, width, host.statusBarPx() + reach)
            } else {
                SelRect(0, height - host.navigationBarPx() - reach, width, height)
            }
        }
        if (bandView != null && !hidden) {
            val inflate = host.px(HIGHLIGHT_INFLATE)
            val line = host.px(HIGHLIGHT_EDGE)
            ui?.session?.active.orEmpty().forEach { unit ->
                val b = unit.bounds
                val box = SelRect(b.left - inflate, b.top - inflate, b.right + inflate, b.bottom + inflate)
                highlighted += box
                // The box's outline is nearly opaque.
                covered += SelRect(box.left - line, box.top - line, box.right + line, box.top + line)
                covered += SelRect(box.left - line, box.bottom - line, box.right + line, box.bottom + line)
                covered += SelRect(box.left - line, box.top, box.left + line, box.bottom)
                covered += SelRect(box.right - line, box.top, box.right + line, box.bottom)
            }
        }
        val changed = gate.ownWindows(
            host.now(),
            FrameGate.cellsIn(covered, width, height),
            FrameGate.cellsIn(highlighted, width, height),
        )
        if (changed && isReading) recheckLater()
    }

    /** One look at the newest frame once our windows are certainly where they are going. */
    private fun recheckLater() {
        recheckJob?.cancel()
        recheckJob = host.scope.launch {
            delay(RECHECK_MS)
            if (gate.recheck(host.now()) == FrameGate.Event.MOVING) onMoving()
        }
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
            unit.id to (pair?.let { translator.chip(unit.text, it) } ?: ChipText.Loading)
        }
        var changed = false
        if (translations != state.translations) {
            ui = state.copy(translations = translations)
            changed = true
        }
        if (placeCard()) changed = true
        // The highlight and the card are in the next frames; that is not the page changing.
        if (changed) syncGate()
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
        cardMaxPx = (height * CARD_MAX_HEIGHT_FRACTION).toInt()
        val density = host.service.resources.displayMetrics.density
        val actions = ReadingCardActions(
            onPrevious = { step(forward = false) },
            onNext = { step(forward = true) },
            onClose = { stop() },
            onOpenDetail = onOpenDetail,
            onRetry = ::retry,
            onToggleDetails = ::toggleDetails,
            onSpeak = ::speak,
        )
        lateinit var view: View
        view = host.composeView(followAppTheme = false) {
            ui?.let { state ->
                ReadingCard(
                    state = state,
                    actions = actions,
                    maxHeight = (cardMaxPx / density).dp,
                    anchorBottom = !cardIsAtTop,
                    onHeight = { h ->
                        if (!state.detailsOpen && h != closedCardHeightPx) {
                            closedCardHeightPx = h
                            // Not inside the layout pass that reported it.
                            view.post { if (cardView === view && placeCard()) syncGate() }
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
     * Puts the card at the bottom, or at the top when the highlighted text would be under it, and
     * sets how tall it may get. Returns true when either changed.
     */
    private fun placeCard(): Boolean {
        val view = cardView ?: return false
        val params = cardParams ?: return false
        val state = ui ?: return false
        val active = state.session.active
        val (_, height) = host.displaySize()
        val margin = host.px(Margin)
        val navBar = host.navigationBarPx()
        val boxes = active.map { it.bounds }
        val closedMax = (height * CARD_MAX_HEIGHT_FRACTION).toInt()
        val slot = if (state.detailsOpen) {
            openCardSlot(
                gap = host.px(CARD_GAP),
                // The highlight reaches a little past the text.
                highlight = highlightOf(boxes, around = host.px(HIGHLIGHT_INFLATE) + host.px(HIGHLIGHT_EDGE)),
                screenHeight = height,
                topInset = host.statusBarPx(),
                bottomInset = navBar,
                margin = margin,
                maxHeight = (height * CARD_OPEN_HEIGHT_FRACTION).toInt(),
                minHeight = host.px(CARD_MIN_OPEN_HEIGHT),
                fallbackHeight = closedMax,
            )
        } else {
            val bounds = highlightOf(boxes, around = 0)
            val reserve = max(closedCardHeightPx, host.px(CARD_MIN_RESERVE)) + navBar + margin
            CardSlot(bounds != null && cardAtTop(bounds, height, reserve), closedMax)
        }
        // Numbers only: what the card was placed by.
        if (Log.isLoggable(TAG, Log.DEBUG)) {
            Log.d(TAG, "card open=${state.detailsOpen} screen=$height nav=$navBar boxes=${boxes.map { "${it.top}-${it.bottom}" }} top=${slot.atTop} max=${slot.maxHeight}")
        }
        var changed = slot.maxHeight != cardMaxPx
        cardMaxPx = slot.maxHeight
        if (slot.atTop != cardIsAtTop) {
            cardIsAtTop = slot.atTop
            params.gravity = (if (slot.atTop) Gravity.TOP else Gravity.BOTTOM) or Gravity.START
            params.y = (if (slot.atTop) host.statusBarPx() else navBar) + margin
            host.update(view, params)
            changed = true
        }
        return changed
    }

    // ---- Translations ----------------------------------------------------------------------

    /** The card's "Try again": forget what failed on screen and ask for it now. */
    private fun retry() {
        val state = ui ?: return
        val pair = lang ?: return
        translator.forgetFailed(state.session.active, pair)
        publish()
        requestTranslations()
    }

    private fun lineLang(settings: Settings) = LineLang(
        settings.targetLang,
        settings.sourceLang,
        if (settings.useFakeApi) LineLang.FAKE_SERVER else settings.apiBaseUrl,
    )

    /** Asks for the lines on screen that are not known yet; see [LineTranslator]. */
    private fun requestTranslations() {
        if (ui == null) return
        host.scope.launch {
            val pair = lineLang(host.container.settingsRepository.settings.first())
            lang = pair
            val session = ui?.session ?: return@launch
            translator.request(session, pair, host.displaySize().second - host.navigationBarPx())
        }
    }

    private companion object {
        const val TAG = "MonetLens"
        const val TICK_MS = 100L
        const val RECHECK_MS = 500L
        val HIGHLIGHT_EDGE = 2.dp
        const val FRAME_POLL_MS = 16L
        val CARD_GAP = Spacing.x2
        // After re-attaching an idle display the first frame can take a moment.
        const val FRAME_ATTEMPTS = 14
        const val FRAME_RETRY_MS = 100L
        const val DISPLAY_CHANGE_SETTLE_MS = 600L
        const val TOOLBAR_HEIGHT_DP = 56
        const val DEFAULT_CARD_ALPHA = 0.9f
        const val CARD_MAX_HEIGHT_FRACTION = 0.35f
        /** With the word details open, where there is room beside the highlight. */
        const val CARD_OPEN_HEIGHT_FRACTION = 0.5f
        val CARD_MIN_OPEN_HEIGHT = 180.dp
        val Margin = Spacing.x3

        /** Card height assumed before it has been measured. */
        val CARD_MIN_RESERVE = 120.dp
    }
}
