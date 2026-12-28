package dev.monet.app.feature.lens

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.roundToInt

/*
 * The arithmetic of dragging the bubble, without any Android in it.
 *
 * Everything is measured on the screen (MotionEvent.rawX/rawY). The window moves asynchronously, so
 * a position relative to the window says nothing reliable about where the finger is; the only window
 * position used is the one it had when the finger went down.
 */

/** Top-left corner of the bubble's window, in display pixels. */
data class BubblePoint(val x: Int, val y: Int)

/** Where the window's top-left corner may be: inside the screen and clear of the system bars. */
data class BubbleBounds(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    fun clamp(x: Float, y: Float) = BubblePoint(
        x.roundToInt().coerceIn(left, right.coerceAtLeast(left)),
        y.roundToInt().coerceIn(top, bottom.coerceAtLeast(top)),
    )
}

/** How long a stretch of the finger's path gives the fling velocity, and when it counts as stopped. */
private const val VELOCITY_WINDOW_MS = 100L
private const val VELOCITY_STALE_MS = 60L

/** One touch on the bubble, from down to up: a tap, a long press or a drag, never two of them. */
class BubbleGesture(private val slop: Float) {
    sealed interface Release {
        data object Tap : Release

        /** Velocity of the finger when it lifted, in pixels per second. */
        data class Drag(val vx: Float, val vy: Float) : Release

        /** A long press that already did its job, or a touch that was cancelled. */
        data object Nothing : Release
    }

    private class Sample(val x: Float, val y: Float, val timeMs: Long)

    var isActive = false
        private set
    var isDragging = false
        private set
    private var longPressed = false

    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var startX = 0
    private var startY = 0
    private val samples = ArrayDeque<Sample>()

    fun down(rawX: Float, rawY: Float, window: BubblePoint, timeMs: Long) {
        isActive = true
        isDragging = false
        longPressed = false
        downX = rawX
        downY = rawY
        startX = window.x
        startY = window.y
        samples.clear()
        record(rawX, rawY, timeMs)
    }

    /** @return true once the touch is a drag. */
    fun move(rawX: Float, rawY: Float, timeMs: Long): Boolean {
        if (!isActive || longPressed) return false
        record(rawX, rawY, timeMs)
        if (!isDragging && hypot(rawX - downX, rawY - downY) > slop) isDragging = true
        return isDragging
    }

    /** The window was moved for another reason (the pill closed): keep dragging from where it is now. */
    fun shift(dx: Int, dy: Int) {
        startX += dx
        startY += dy
    }

    /** Where the window belongs now: as far from where it started as the finger is from where it went down. */
    fun position(bounds: BubbleBounds): BubblePoint =
        bounds.clamp(startX + (lastX - downX), startY + (lastY - downY))

    /** The finger has stayed down long enough. @return true when that means a long press. */
    fun longPress(): Boolean {
        if (!isActive || isDragging || longPressed) return false
        longPressed = true
        return true
    }

    fun up(timeMs: Long): Release {
        if (!isActive) return Release.Nothing
        isActive = false
        return when {
            isDragging -> velocity(timeMs)
            longPressed -> Release.Nothing
            else -> Release.Tap
        }
    }

    fun cancel() {
        isActive = false
    }

    private fun record(x: Float, y: Float, timeMs: Long) {
        lastX = x
        lastY = y
        samples.addLast(Sample(x, y, timeMs))
        while (samples.size > 2 && timeMs - samples.first().timeMs > VELOCITY_WINDOW_MS) samples.removeFirst()
    }

    private fun velocity(upMs: Long): Release.Drag {
        val first = samples.first()
        val last = samples.last()
        val span = last.timeMs - first.timeMs
        if (span <= 0 || upMs - last.timeMs > VELOCITY_STALE_MS) return Release.Drag(0f, 0f)
        return Release.Drag((last.x - first.x) * 1000f / span, (last.y - first.y) * 1000f / span)
    }
}

/** How far ahead, in seconds, a fling carries the bubble when picking where it lands. */
private const val PROJECTION_S = 0.15f

/** The nearest side edge to where the fling is heading, at the height it was heading to. */
fun flingTarget(from: BubblePoint, vx: Float, vy: Float, bounds: BubbleBounds): BubblePoint {
    val x = from.x + vx * PROJECTION_S
    val toRight = x >= (bounds.left + bounds.right) / 2f
    return bounds.clamp((if (toRight) bounds.right else bounds.left).toFloat(), from.y + vy * PROJECTION_S)
}

private const val SPRING_RESPONSE_S = 0.3f
private const val SETTLED_PX = 0.5f
private const val MAX_GLIDE_S = 1f

/**
 * A critically damped spring from [from] to [to] that starts with the finger's velocity. The position
 * is a function of the time since release, so a late frame does not slow it down.
 */
class BubbleSpring(
    private val from: BubblePoint,
    private val vx: Float,
    private val vy: Float,
    val to: BubblePoint,
) {
    private val omega = (2 * PI / SPRING_RESPONSE_S).toFloat()

    private fun offset(distance: Float, velocity: Float, t: Float): Float =
        (distance + (velocity + omega * distance) * t) * exp(-omega * t)

    private fun offsetX(t: Float) = offset((from.x - to.x).toFloat(), vx, t)

    private fun offsetY(t: Float) = offset((from.y - to.y).toFloat(), vy, t)

    fun at(seconds: Float, bounds: BubbleBounds): BubblePoint =
        bounds.clamp(to.x + offsetX(seconds), to.y + offsetY(seconds))

    fun settled(seconds: Float): Boolean =
        seconds >= MAX_GLIDE_S || (seconds > 0.05f && abs(offsetX(seconds)) < SETTLED_PX && abs(offsetY(seconds)) < SETTLED_PX)
}
