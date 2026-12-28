package dev.monet.app.feature.lens.capture

/** Whether the newest frame can be read after our windows changed. */
enum class FrameChoice {
    WAIT,

    /** It was composed after the change was drawn: our windows are not in it. */
    CLEAN,

    /** Time is up: read it, but trust nothing where our windows were. */
    DOUBTFUL,
}

/** A later frame may still replace the first one after a change: a window fading out, say. */
const val FRAME_SETTLE_NANOS = 100_000_000L

/** How long a read waits for a clean frame at most. */
const val FRAME_LIMIT_NANOS = 600_000_000L

/**
 * All times are on the monotonic clock, in nanoseconds. [drawnAt] is when our windows were last
 * drawn after the change (null while they have not been) and [frameAt] when the newest frame was
 * composed (null without one).
 */
fun chooseFrame(drawnAt: Long?, frameAt: Long?, now: Long, startedAt: Long): FrameChoice = when {
    drawnAt != null && frameAt != null && frameAt > drawnAt && now - drawnAt >= FRAME_SETTLE_NANOS -> FrameChoice.CLEAN
    now - startedAt >= FRAME_LIMIT_NANOS -> FrameChoice.DOUBTFUL
    else -> FrameChoice.WAIT
}
