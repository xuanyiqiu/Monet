package dev.monet.app.feature.lens.capture

/**
 * Who needs the screen mirrored right now. Every [acquire] gives its own hold, and releasing one
 * never affects another: a cancelled selection cleaning up cannot switch off a newer one's capture.
 */
class CaptureHolds {
    private val live = HashSet<Long>()
    private var next = 0L

    val isHeld: Boolean @Synchronized get() = live.isNotEmpty()

    @Synchronized
    fun acquire(): Long {
        val id = next++
        live.add(id)
        return id
    }

    /** True when the hold existed (releasing twice is harmless). */
    @Synchronized
    fun release(id: Long): Boolean = live.remove(id)
}

/** One caller's claim on the capture; [release] is idempotent. */
class CaptureHold internal constructor(private val onRelease: () -> Unit) {
    private var released = false

    @Synchronized
    fun release() {
        if (released) return
        released = true
        onRelease()
    }
}
