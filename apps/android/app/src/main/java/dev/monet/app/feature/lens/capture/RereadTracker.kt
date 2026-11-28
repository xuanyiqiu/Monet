package dev.monet.app.feature.lens.capture

/**
 * Remembers that the page moved and the screen still has to be read again. It outlives the
 * [FrameGate]'s own moving state: the Lens redrawing its windows (a late translation, the card
 * moving) clears that, but the highlight and card stay hidden until a read has actually finished.
 */
class RereadTracker {
    @Volatile var pending: Boolean = false
        private set

    fun onMoving() {
        pending = true
    }

    /** A read finished (or failed): the windows may show again. */
    fun done() {
        pending = false
    }

    fun clear() = done()

    /** The settle timer has work while the gate sees motion or a reread is owed. */
    fun needsTimer(gate: FrameGate): Boolean = gate.isMoving || pending

    /** Next event for the timer; a pending reread whose motion was cleared counts as settled. */
    fun nextEvent(gate: FrameGate, nowMs: Long): FrameGate.Event = when {
        gate.isMoving -> gate.onTick(nowMs)
        pending -> FrameGate.Event.SETTLED
        else -> FrameGate.Event.NONE
    }
}
