package dev.monet.app.feature.lens

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Choreographer
import android.view.MotionEvent
import android.view.ViewConfiguration

/** How often, while the bubble moves, the page reader is told where it is. */
private const val NOTIFY_EVERY_MS = 150L

/**
 * Drives [BubbleGesture] from the bubble's touch events and moves its window: at most once per frame
 * under the finger, then with a spring to the nearest edge.
 */
internal class BubbleTouch(
    private val context: Context,
    private val window: Window,
) {
    /** What the service does with the gesture. */
    interface Window {
        fun position(): BubblePoint
        fun bounds(): BubbleBounds
        fun moveTo(point: BubblePoint)
        fun onHeld(held: Boolean)
        fun onTap()
        fun onLongPress()

        /** A drag began: close whatever should not travel with the bubble. */
        fun onDragStart()

        /** The bubble is now heading for, or resting at, [target]. */
        fun onReleased(target: BubblePoint)

        /** The bubble moved; the screen reader must not take that for the page changing. */
        fun onMoved()
    }

    private val handler = Handler(Looper.getMainLooper())
    private val choreographer = Choreographer.getInstance()
    private val gesture = BubbleGesture(ViewConfiguration.get(context).scaledTouchSlop.toFloat())
    private var pointerId = -1
    private var notifiedAt = 0L

    private var pending: BubblePoint? = null
    private var dragFrameScheduled = false
    private val dragFrame = Choreographer.FrameCallback { frameNanos ->
        dragFrameScheduled = false
        applyPending(frameNanos / 1_000_000)
    }

    private var glide: Choreographer.FrameCallback? = null

    private val longPress = Runnable {
        if (gesture.longPress()) window.onLongPress()
    }

    fun onTouch(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                stopGlide()
                pointerId = event.getPointerId(0)
                gesture.down(event.rawX, event.rawY, window.position(), event.eventTime)
                window.onHeld(true)
                handler.postDelayed(longPress, ViewConfiguration.getLongPressTimeout().toLong())
            }
            MotionEvent.ACTION_MOVE -> {
                // Only the finger that went down counts. rawX is the first pointer's; the others are
                // at the same offset from the screen.
                val i = event.findPointerIndex(pointerId)
                if (gesture.isActive && i >= 0) {
                    moved(event.rawX + event.getX(i) - event.getX(0), event.rawY + event.getY(i) - event.getY(0), event.eventTime)
                }
            }
            MotionEvent.ACTION_POINTER_UP -> if (event.getPointerId(event.actionIndex) == pointerId) release(event.eventTime)
            MotionEvent.ACTION_UP -> release(event.eventTime)
            MotionEvent.ACTION_CANCEL -> cancel()
        }
        return true
    }

    private fun moved(rawX: Float, rawY: Float, timeMs: Long) {
        val wasDragging = gesture.isDragging
        if (!gesture.move(rawX, rawY, timeMs)) return
        if (!wasDragging) {
            handler.removeCallbacks(longPress)
            val before = window.position()
            window.onDragStart()
            val after = window.position()
            gesture.shift(after.x - before.x, after.y - before.y)
            window.onMoved()
            notifiedAt = timeMs
        }
        pending = gesture.position(window.bounds())
        if (!dragFrameScheduled) {
            dragFrameScheduled = true
            choreographer.postFrameCallback(dragFrame)
        }
    }

    private fun applyPending(timeMs: Long) {
        val point = pending ?: return
        pending = null
        window.moveTo(point)
        if (timeMs - notifiedAt >= NOTIFY_EVERY_MS) {
            notifiedAt = timeMs
            window.onMoved()
        }
    }

    private fun release(timeMs: Long) {
        if (!gesture.isActive) return
        handler.removeCallbacks(longPress)
        val release = gesture.up(timeMs)
        flush()
        when (release) {
            is BubbleGesture.Release.Drag -> glideFrom(window.position(), release.vx, release.vy)
            BubbleGesture.Release.Tap -> window.onTap()
            BubbleGesture.Release.Nothing -> Unit
        }
        window.onHeld(false)
    }

    /** Ends the touch and any glide where they are: the system cancelled, or the screen changed. */
    fun cancel() {
        handler.removeCallbacks(longPress)
        val wasDragging = gesture.isActive && gesture.isDragging
        val wasHeld = gesture.isActive
        gesture.cancel()
        flush()
        stopGlide()
        if (wasDragging) glideFrom(window.position(), 0f, 0f)
        if (wasHeld) window.onHeld(false)
    }

    /** Puts the window where the finger last asked, without waiting for the frame. */
    private fun flush() {
        if (dragFrameScheduled) {
            choreographer.removeFrameCallback(dragFrame)
            dragFrameScheduled = false
        }
        pending?.let(window::moveTo)
        pending = null
    }

    fun stopGlide() {
        glide?.let(choreographer::removeFrameCallback)
        glide = null
    }

    private fun glideFrom(from: BubblePoint, vx: Float, vy: Float) {
        val bounds = window.bounds()
        val target = flingTarget(from, vx, vy, bounds)
        window.onReleased(target)
        if (animationsOff()) {
            window.moveTo(target)
            window.onMoved()
            return
        }
        val spring = BubbleSpring(from, vx, vy, target)
        var startNanos = 0L
        val frame = object : Choreographer.FrameCallback {
            override fun doFrame(frameTimeNanos: Long) {
                if (startNanos == 0L) startNanos = frameTimeNanos
                // One frame has passed by the time the first callback runs.
                val seconds = (frameTimeNanos - startNanos) / 1e9f + 1f / 60
                val done = spring.settled(seconds)
                window.moveTo(if (done) target else spring.at(seconds, bounds))
                val timeMs = frameTimeNanos / 1_000_000
                if (done || timeMs - notifiedAt >= NOTIFY_EVERY_MS) {
                    notifiedAt = timeMs
                    window.onMoved()
                }
                if (done) glide = null else choreographer.postFrameCallback(this)
            }
        }
        glide = frame
        choreographer.postFrameCallback(frame)
    }

    private fun animationsOff(): Boolean =
        Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
}
