package dev.monet.app.core.network

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** Allows an action at most once per [intervalMs]; pure so it is unit-testable. */
class Throttle(private val intervalMs: Long, private val clock: () -> Long) {
    private var last: Long? = null

    /** True (and starts a new window) when the action may run now. */
    @Synchronized
    fun tryAcquire(): Boolean {
        val now = clock()
        val prev = last
        if (prev != null && now - prev < intervalMs) return false
        last = now
        return true
    }
}

/**
 * Best-effort wake-up of the server (Cloud Run scales to zero, the first request after idle is slow).
 * Fire-and-forget on IO, errors swallowed, at most once per [PREWARM_INTERVAL_MS].
 */
class ServerPrewarmer(
    private val api: MonetApi,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    clock: () -> Long = android.os.SystemClock::elapsedRealtime,
) {
    private val throttle = Throttle(PREWARM_INTERVAL_MS, clock)

    fun prewarm() {
        if (!throttle.tryAcquire()) return
        scope.launch {
            try {
                api.health()
            } catch (e: Exception) {
                // Best effort: a failed warm-up changes nothing for the user.
            }
        }
    }

    companion object {
        const val PREWARM_INTERVAL_MS = 2 * 60 * 1000L
    }
}
