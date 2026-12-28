package dev.monet.app.feature.lens.capture

import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

/** The seal color of the highlight, as luma, and how opaque its fill is (see the reading band). */
private const val SEAL_LUMA = 102f
private const val HIGHLIGHT_ALPHA = 0.28f

/** With fewer cells than this left to compare, the gate cannot tell and waits for the windows to be still. */
private const val MIN_COMPARED_FRACTION = 0.15f

/**
 * Decides when the screen under the Lens has changed enough to be read again.
 *
 * It works on tiny frame signatures (a [COLS] x [ROWS] grid of luma samples), so it is cheap enough
 * to run on every captured frame. The flow is: the page starts changing ([Event.MOVING], hide the
 * stale overlays) and, once nothing has moved for [settleMs], it has settled ([Event.SETTLED], read
 * again). A page that never settles, such as a video, ends in [Event.RESTLESS].
 *
 * The Lens draws its own windows into the captured frames, and the gate never stops watching for
 * them: [ownWindows] says which cells they cover. Cells under an opaque window are left out; cells
 * under the translucent highlight have its tint taken off again. The page is compared with the frame
 * that was read ([expect]), so a scroll is noticed whenever it happens, also while we draw.
 */
class FrameGate(
    private val changedFraction: Float = 0.05f,
    private val motionFraction: Float = 0.01f,
    private val cellDelta: Int = 20,
    private val settleMs: Long = 300,
    /** How long a window that changed may still be seen where it was. */
    private val transitionMs: Long = 450,
    private val maxMovingMs: Long = 4_000,
) {
    enum class Event { NONE, MOVING, SETTLED, RESTLESS }

    /** The page as it should still look, without our highlight; [known] says which cells of it we have. */
    private var baseline: ByteArray? = null
    private var known = BooleanArray(0)
    private var last: ByteArray? = null

    private var hidden = BooleanArray(COLS * ROWS)
    private var tinted = BooleanArray(COLS * ROWS)
    private var oldHidden = BooleanArray(COLS * ROWS)
    private var oldTinted = BooleanArray(COLS * ROWS)
    private var transitionUntil = 0L

    private var moving = false
    private var movingSince = 0L
    private var lastMotionAt = 0L

    /** True from [Event.MOVING] until [onTick] reports the page settled or restless: the only time a timer is needed. */
    val isMoving: Boolean @Synchronized get() = moving

    /**
     * The Lens's windows now cover the [covered] cells and tint the [highlighted] ones. Until the
     * change has certainly reached the frames, both where they were and where they are count.
     * Returns false when nothing changed.
     */
    @Synchronized
    fun ownWindows(nowMs: Long, covered: BooleanArray, highlighted: BooleanArray): Boolean {
        if (covered.contentEquals(hidden) && highlighted.contentEquals(tinted)) return false
        val running = nowMs < transitionUntil
        oldHidden = BooleanArray(hidden.size) { hidden[it] || (running && oldHidden[it]) }
        oldTinted = BooleanArray(tinted.size) { tinted[it] || (running && oldTinted[it]) }
        hidden = covered.copyOf()
        tinted = highlighted.copyOf()
        transitionUntil = nowMs + transitionMs
        return true
    }

    /** [signature] is the frame that was just read: from now on the screen is compared with it. */
    @Synchronized
    fun expect(signature: ByteArray) {
        if (moving) return
        baseline = signature.copyOf()
        known = BooleanArray(signature.size) { !(it < hidden.size && (hidden[it] || tinted[it])) }
    }

    /** Forgets the page: for when reading stops, so the next one does not start in an old movement. */
    @Synchronized
    fun reset() {
        moving = false
        baseline = null
        last = null
    }

    /** Stops following a movement, for when something of ours that covered the screen is gone. */
    @Synchronized
    fun resume(nowMs: Long) {
        moving = false
        transitionUntil = nowMs + transitionMs
        oldHidden = BooleanArray(hidden.size) { true }
    }

    /** Feed every captured frame. Returns [Event.MOVING] once, when the page starts to change. */
    @Synchronized
    fun onFrame(signature: ByteArray, nowMs: Long): Event {
        val previous = last
        last = signature
        if (moving) {
            if (previous == null || changedBetween(signature, previous, nowMs) >= motionFraction) lastMotionAt = nowMs
            return Event.NONE
        }
        return compare(signature, previous, nowMs)
    }

    /**
     * Compares the newest frame again, without a new one: frames only come when the screen changes,
     * so a page that moved and stopped while nothing could be compared would otherwise be missed.
     */
    @Synchronized
    fun recheck(nowMs: Long): Event {
        val newest = last
        return if (moving || newest == null) Event.NONE else compare(newest, null, nowMs)
    }

    private fun compare(signature: ByteArray, previous: ByteArray?, nowMs: Long): Event {
        if (baseline?.size != signature.size) {
            // Without a frame that was read, the one before this is what the page looked like.
            val from = previous ?: signature
            if (from.size != signature.size) return startMoving(nowMs)
            baseline = from.copyOf()
            known = BooleanArray(from.size) { !(covered(it, nowMs) || highlighted(it, nowMs)) }
        }
        val base = baseline!!
        var compared = 0
        var changed = 0
        for (i in signature.indices) {
            if (covered(i, nowMs)) {
                known[i] = false
                continue
            }
            val value = signature[i].toInt() and 0xFF
            if (!known[i]) {
                // Just uncovered: what is there now is all we know of this cell.
                base[i] = (if (i < tinted.size && tinted[i]) untinted(value) else value).toByte()
                known[i] = true
                continue
            }
            compared++
            if (difference(value, base[i].toInt() and 0xFF, highlighted(i, nowMs)) > cellDelta) changed++
        }
        if (compared < signature.size * MIN_COMPARED_FRACTION) return Event.NONE
        return if (changed >= compared * changedFraction) startMoving(nowMs) else Event.NONE
    }

    private fun startMoving(nowMs: Long): Event {
        moving = true
        movingSince = nowMs
        lastMotionAt = nowMs
        return Event.MOVING
    }

    private fun covered(i: Int, nowMs: Long) = i < hidden.size && (hidden[i] || (nowMs < transitionUntil && oldHidden[i]))

    private fun highlighted(i: Int, nowMs: Long) = i < tinted.size && (tinted[i] || (nowMs < transitionUntil && oldTinted[i]))

    private fun untinted(value: Int): Int = ((value - HIGHLIGHT_ALPHA * SEAL_LUMA) / (1 - HIGHLIGHT_ALPHA)).roundToInt().coerceIn(0, 255)

    /** How far a cell is from the page, which may or may not be drawn under the highlight just now. */
    private fun difference(value: Int, page: Int, highlight: Boolean): Int {
        val plain = abs(value - page)
        return if (highlight) min(plain, abs(untinted(value) - page)) else plain
    }

    /** Call periodically: a screen that stopped changing produces no frames to react to. */
    @Synchronized
    fun onTick(nowMs: Long): Event {
        if (!moving) return Event.NONE
        val event = when {
            nowMs - lastMotionAt >= settleMs -> Event.SETTLED
            nowMs - movingSince >= maxMovingMs -> Event.RESTLESS
            else -> return Event.NONE
        }
        moving = false
        baseline = null
        return event
    }

    /** Fraction of the uncovered cells that differ between two frames; different sizes count as all changed. */
    private fun changedBetween(a: ByteArray, b: ByteArray, nowMs: Long): Float {
        if (a.size != b.size || a.isEmpty()) return 1f
        var compared = 0
        var count = 0
        for (i in a.indices) {
            if (covered(i, nowMs)) continue
            compared++
            val x = a[i].toInt() and 0xFF
            val y = b[i].toInt() and 0xFF
            val highlight = highlighted(i, nowMs)
            if (min(difference(x, y, highlight), difference(y, x, highlight)) > cellDelta) count++
        }
        return if (compared == 0) 0f else count.toFloat() / compared
    }

    companion object {
        const val COLS = 32
        const val ROWS = 64

        /** The signature of a frame that was profiled: the same samples the capture takes of every frame. */
        fun signatureOf(profile: FrameProfile): ByteArray = ByteArray(COLS * ROWS) {
            val y = ((it / COLS + 0.5f) * profile.height / ROWS).toInt().coerceAtMost(profile.height - 1)
            val x = ((it % COLS + 0.5f) * profile.width / COLS).toInt().coerceAtMost(profile.width - 1)
            profile.luma(y, x).toByte()
        }

        /** The cells whose sample lies in one of [regions], on a screen of [width] x [height]. */
        fun cellsIn(regions: List<SelRect>, width: Int, height: Int): BooleanArray = BooleanArray(COLS * ROWS) {
            val x = (it % COLS + 0.5f) * width / COLS
            val y = (it / COLS + 0.5f) * height / ROWS
            regions.any { r -> x >= r.left && x < r.right && y >= r.top && y < r.bottom }
        }
    }
}
