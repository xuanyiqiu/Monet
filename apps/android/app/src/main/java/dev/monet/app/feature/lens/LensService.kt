package dev.monet.app.feature.lens

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import android.view.View
import android.view.WindowManager
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.IntentCompat
import dev.monet.app.MainActivity
import dev.monet.app.R
import dev.monet.app.feature.lens.capture.ScreenCapturer
import dev.monet.app.feature.lens.capture.ScreenTextRecognizer
import dev.monet.app.feature.lens.capture.SelRect
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Foreground service behind the Lens. It owns the floating bubble with its mode pill and the screen
 * capture session; reading ([ReadingController]), selecting ([SelectController]) and the details
 * sheet ([DetailOverlay]) are separate parts that draw their own windows through [LensHost].
 *
 * Start it with the MediaProjection consent result (see [startLens]). If Android later ends the
 * capture, the bubble stays and offers to resume it ([CaptureConsentActivity]).
 */
class LensService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val owner = ServiceLifecycleOwner()
    private val recognizer by lazy { ScreenTextRecognizer() }

    private lateinit var host: LensHost
    private lateinit var reading: ReadingController
    private lateinit var select: SelectController
    private lateinit var detail: DetailOverlay

    private var capturer: ScreenCapturer? = null
    private var started = false
    private var displaySize = 0 to 0

    /** What the user asked for when capture turned out to be missing; runs once it is back. */
    private var afterCapture: (() -> Unit)? = null

    private var bubbleView: ComposeView? = null
    private lateinit var bubbleParams: WindowManager.LayoutParams
    private var expanded by mutableStateOf(false)
    private var rightSide by mutableStateOf(true)
    private var collapsedY = 0
    private var held by mutableStateOf(false)
    private var raisePending = false
    private val touch by lazy { BubbleTouch(this, bubbleWindow) }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        (application as dev.monet.app.MonetApp).container.prewarmer.prewarm()
        val channel = NotificationChannel(CHANNEL_ID, getString(R.string.lens_channel_name), NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
        val resultData = intent?.let { IntentCompat.getParcelableExtra(it, EXTRA_RESULT_DATA, Intent::class.java) }

        // Must follow startForegroundService() within seconds, even if we then bail out. On
        // Android 14+ the mediaProjection type is only allowed once the consent result is in hand.
        val withProjection = resultData != null || capturer != null
        val type = if (withProjection) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        } else {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(), type)

        if (!canDrawOverlays(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (!started) {
            started = true
            startLensUi()
        }
        if (resultData != null) attachCapturer(resultCode, resultData)
        return START_NOT_STICKY
    }

    private fun startLensUi() {
        owner.start()
        host = LensHost(this, scope, owner)
        displaySize = host.displaySize()
        detail = DetailOverlay(host, onOpenChanged = ::onCoverChanged)
        reading = ReadingController(
            host = host,
            recognizer = recognizer,
            capturer = { capturer },
            ownRegions = ::controlRegions,
            ownZones = ::controlZones,
            prepareCapture = ::collapseForCapture,
            bubble = { bubbleView },
            raiseBubble = ::raiseBubble,
            onOpenDetail = { text -> detail.open(text) },
            onNeedCapture = { requestCapture(then = { reading.start() }) },
        )
        select = SelectController(
            host = host,
            recognizer = recognizer,
            capturer = { capturer },
            setBubbleVisible = { visible -> bubbleView?.visibility = if (visible) View.VISIBLE else View.INVISIBLE },
            prepareCapture = ::collapseForCapture,
            onOpenDetail = { text -> detail.open(text) },
            onNeedCapture = { requestCapture(then = { select.start() }) },
            onOpenChanged = ::onCoverChanged,
        )
        addBubble()
        LensState.update { it.copy(running = true, mode = LensMode.AUTO, captureLost = false) }
        scope.launch {
            host.container.settingsRepository.settings.collect { settings ->
                LensState.update { it.copy(linesPerStep = settings.linesPerStep, overlayOpacity = settings.overlayOpacity) }
                reading.setLinesPerStep(settings.linesPerStep)
                reading.setOverlayOpacity(settings.overlayOpacity)
                reading.applyChipTextScale(settings.chipSize.scale)
            }
        }
    }

    override fun onDestroy() {
        if (started) {
            touch.cancel()
            touch.stopGlide()
            select.close()
            detail.close()
            reading.stop()
            host.remove(bubbleView)
            bubbleView = null
            owner.stop()
        }
        capturer?.release()
        capturer = null
        runCatching { recognizer.close() }
        scope.cancel()
        LensState.update { it.copy(running = false, reading = null, captureLost = false) }
        super.onDestroy()
    }

    // ---- Screen capture --------------------------------------------------------------------

    private fun attachCapturer(resultCode: Int, resultData: Intent) {
        capturer?.release()
        capturer = runCatching { ScreenCapturer(this, resultCode, resultData, onStopped = ::onCaptureEnded) }
            .onFailure { Log.e(TAG, "Screen capture could not start", it) }
            .getOrNull()
        LensState.update { it.copy(captureLost = capturer == null) }
        val pending = afterCapture
        afterCapture = null
        if (capturer != null) pending?.invoke()
    }

    /** Android ended the projection: the device was locked or the user stopped sharing. */
    private fun onCaptureEnded() {
        capturer?.release()
        capturer = null
        if (!started) return
        select.close()
        reading.stop()
        LensState.update { it.copy(captureLost = true) }
        host.toast(R.string.lens_toast_capture_ended)
    }

    private fun requestCapture(then: (() -> Unit)? = null) {
        afterCapture = then
        applyExpanded(false)
        startActivity(Intent(this, CaptureConsentActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!started) return
        val size = host.displaySize()
        if (size == displaySize) return
        // A drag is ended while the old size still stands: its side is chosen from where it was.
        touch.cancel()
        touch.stopGlide()
        displaySize = size
        capturer?.resizeToDisplay()
        select.close()
        reading.onDisplayChanged()
        // Keep the bubble on its edge of the new screen, collapsed.
        expanded = false
        val bounds = bubbleBounds()
        bubbleParams.width = host.px(BubbleSlot)
        bubbleParams.x = if (rightSide) bounds.right else bounds.left
        bubbleParams.y = bounds.clamp(bubbleParams.x.toFloat(), collapsedY.toFloat()).y
        collapsedY = bubbleParams.y
        bubbleView?.let { host.update(it, bubbleParams) }
    }

    // ---- Bubble and pill -------------------------------------------------------------------

    private fun addBubble() {
        // In display pixels, like every other window of the Lens, so the finger, the screen edges and
        // the captured frames share one set of coordinates.
        bubbleParams = host.params(
            host.px(BubbleSlot),
            WindowManager.LayoutParams.WRAP_CONTENT,
            y = displaySize.second / 3,
        ).apply { x = bubbleBounds().right }
        collapsedY = bubbleParams.y
        rightSide = true

        val settingsRepository = host.container.settingsRepository
        val actions = LensOverlayActions(
            onToggle = { applyExpanded(!expanded) },
            onTurnOff = { stopSelf() },
            onBubbleTouch = { touch.onTouch(it) },
            onMode = { mode ->
                if (mode == LensMode.OFF) {
                    stopSelf()
                } else {
                    if (mode == LensMode.SELECT) reading.stop()
                    LensState.update { it.copy(mode = mode) }
                }
            },
            onLines = { lines -> scope.launch { settingsRepository.setLinesPerStep(lines) } },
            onRead = { reading.start() },
            onSelect = {
                reading.stop()
                select.start()
            },
            onPrev = { reading.step(forward = false) },
            onNext = { reading.step(forward = true) },
            onStopReading = { reading.stop() },
            onResumeCapture = { requestCapture() },
        )
        val bubble = host.composeView {
            val state by LensState.state.collectAsState()
            LensOverlay(state, expanded, rightSide, actions, held)
        }
        bubbleView = bubble
        host.add(bubble, bubbleParams)
    }

    /** Windows stack in the order they were added; adding the bubble again puts it back on top. */
    private fun raiseBubble() {
        // Removing the window would end the touch that is on it.
        if (held) {
            raisePending = true
            return
        }
        val bubble = bubbleView ?: return
        host.remove(bubble)
        host.add(bubble, bubbleParams)
    }

    /** Where the bubble (and the pill, when open) is on screen: text under it is not page content. */
    private fun controlRegions(): List<SelRect> {
        val bubble = bubbleView ?: return emptyList()
        if (bubble.visibility != View.VISIBLE || bubble.width == 0) return emptyList()
        val location = IntArray(2)
        bubble.getLocationOnScreen(location)
        return listOf(SelRect(location[0], location[1], location[0] + bubble.width, location[1] + bubble.height))
    }

    /**
     * Where the bubble or the pill is or is about to be: a window that was just moved or resized does
     * not report its new place yet, but its parameters do.
     */
    private fun controlZones(): List<SelRect> {
        if (bubbleView?.visibility != View.VISIBLE) return emptyList()
        val height = if (expanded) pillMaxHeightPx() else host.px(BubbleSlot)
        val zone = SelRect(bubbleParams.x, bubbleParams.y, bubbleParams.x + bubbleParams.width, bubbleParams.y + height)
        return controlRegions() + zone
    }

    private fun collapseForCapture(): Boolean {
        // Not while a finger is on the bubble: the window must not move under it.
        if (!expanded || held) return false
        applyExpanded(false)
        return true
    }

    /** The details sheet or the selection screen covers the page, so reading must not follow what it sees. */
    private fun onCoverChanged(open: Boolean) {
        reading.paused = open || detail.isOpen || select.isOpen
    }

    /** Where the bubble's window may be on the current screen. */
    private fun bubbleBounds(): BubbleBounds {
        val insets = host.systemInsets()
        val size = host.px(BubbleSlot)
        return BubbleBounds(
            left = insets.left,
            top = insets.top,
            right = displaySize.first - insets.right - size,
            bottom = displaySize.second - insets.bottom - size,
        )
    }

    private fun moveBubble(x: Int, y: Int) {
        bubbleParams.x = x
        bubbleParams.y = y
        bubbleView?.let { host.update(it, bubbleParams) }
    }

    private val bubbleWindow = object : BubbleTouch.Window {
        override fun position() = BubblePoint(bubbleParams.x, bubbleParams.y)

        override fun bounds() = bubbleBounds()

        override fun moveTo(point: BubblePoint) {
            moveBubble(point.x, point.y)
            collapsedY = point.y
        }

        override fun onHeld(held: Boolean) {
            this@LensService.held = held
            if (!held && raisePending) {
                raisePending = false
                // Not from inside the touch that is being handled.
                Handler(Looper.getMainLooper()).post { if (bubbleView != null) raiseBubble() }
            }
        }

        override fun onTap() = applyExpanded(!expanded)

        override fun onLongPress() = stopSelf()

        /** The pill does not travel: it closes, and the bubble stays where it was on the screen. */
        override fun onDragStart() {
            if (!expanded) return
            expanded = false
            val width = host.px(BubbleSlot)
            val x = if (rightSide) bubbleParams.x + bubbleParams.width - width else bubbleParams.x
            bubbleParams.width = width
            moveBubble(x, bubbleParams.y)
            collapsedY = bubbleParams.y
        }

        override fun onReleased(target: BubblePoint) {
            rightSide = target.x == bubbleBounds().right
            collapsedY = target.y
        }

        override fun onMoved() = reading.notifyOwnChange()
    }

    private fun applyExpanded(value: Boolean) {
        if (value == expanded && bubbleView != null && bubbleParams.width == host.px(if (value) OverlayPillWidth else BubbleSlot)) return
        touch.stopGlide()
        if (value) collapsedY = bubbleParams.y
        expanded = value
        val bounds = bubbleBounds()
        bubbleParams.width = host.px(if (value) OverlayPillWidth else BubbleSlot)
        bubbleParams.x = if (rightSide) bounds.right + host.px(BubbleSlot) - bubbleParams.width else bounds.left
        // An open pill near the bottom edge would hang off the screen: lift it, and put it back after.
        bubbleParams.y = if (value) {
            pillTop(collapsedY, pillMaxHeightPx(), displaySize.second - host.systemInsets().bottom)
        } else {
            collapsedY
        }
        bubbleView?.let { host.update(it, bubbleParams) }
        if (started) reading.notifyOwnChange()
    }

    /** How tall the open pill can get; large fonts stack its choices. */
    private fun pillMaxHeightPx(): Int =
        (host.px(PILL_MAX_HEIGHT) * maxOf(1f, resources.configuration.fontScale * 0.8f)).toInt()

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, LensService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_lens)
            .setContentTitle(getString(R.string.lens_notification_title))
            .setContentText(getString(R.string.lens_notification_text))
            .setContentIntent(open)
            .addAction(0, getString(R.string.lens_notification_turn_off), stop)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val TAG = "MonetLens"
        private const val CHANNEL_ID = "lens"
        private const val NOTIFICATION_ID = 1
        private val PILL_MAX_HEIGHT = 340.dp
        const val ACTION_STOP = "dev.monet.app.lens.STOP"
        const val EXTRA_RESULT_CODE = "dev.monet.app.lens.RESULT_CODE"
        const val EXTRA_RESULT_DATA = "dev.monet.app.lens.RESULT_DATA"
    }
}
