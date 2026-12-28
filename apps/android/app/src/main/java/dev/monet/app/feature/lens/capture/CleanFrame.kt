package dev.monet.app.feature.lens.capture

/** Whether the newest frame can be read after our windows changed. */
enum class FrameChoice {
    WAIT,

    /** The windows were drawn away a while ago: the newest frame is the screen without them. */
    CLEAN,

    /** Time is up: read it, but trust nothing where our windows were. */
    DOUBTFUL,
}

/** A later frame may still replace the first one after a change: a window fading out, say. */
const val FRAME_SETTLE_NANOS = 120_000_000L

/** How long a read waits to learn that its frame is clean. */
const val FRAME_LIMIT_NANOS = 600_000_000L

/**
 * All times are on the monotonic clock, in nanoseconds. [requestedAt] is when the change of our
 * windows was asked for, [drawnAt] when they were confirmed drawn (null while not) and [frameAt]
 * when the newest frame was composed (null without one). That frame need not be newer than
 * [drawnAt]: a still page gives none after the one that shows the change.
 */
fun chooseFrame(drawnAt: Long?, frameAt: Long?, now: Long, requestedAt: Long): FrameChoice = when {
    drawnAt != null && frameAt != null && frameAt >= requestedAt ->
        if (now - drawnAt >= FRAME_SETTLE_NANOS) FrameChoice.CLEAN else FrameChoice.WAIT
    now - requestedAt >= FRAME_LIMIT_NANOS -> FrameChoice.DOUBTFUL
    else -> FrameChoice.WAIT
}
