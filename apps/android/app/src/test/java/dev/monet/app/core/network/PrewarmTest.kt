package dev.monet.app.core.network

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PrewarmTest {
    @Test
    fun `throttle allows one call per interval`() {
        var now = 0L
        val t = Throttle(120_000) { now }
        assertTrue(t.tryAcquire())
        now = 119_999
        assertFalse(t.tryAcquire())
        now = 120_000
        assertTrue(t.tryAcquire())
        now = 130_000
        assertFalse(t.tryAcquire())
    }

    private class CountingApi(val calls: AtomicInteger, val fail: Boolean = false) : MonetApi by FakeMonetApi(latencyMs = 0) {
        override suspend fun health(): Health {
            calls.incrementAndGet()
            if (fail) throw IllegalStateException("down")
            return Health(status = "ok", version = "t", llmProvider = "t")
        }
    }

    private val scope = CoroutineScope(Dispatchers.Unconfined)

    @Test
    fun `prewarm calls health once, skips within two minutes, calls again after`() {
        var now = 1_000L
        val calls = AtomicInteger()
        val p = ServerPrewarmer(CountingApi(calls), scope) { now }
        p.prewarm()
        assertEquals(1, calls.get())
        now += 119_000
        p.prewarm()
        assertEquals(1, calls.get())
        now += 1_000
        p.prewarm()
        assertEquals(2, calls.get())
    }

    @Test
    fun `prewarm swallows errors from health`() {
        val calls = AtomicInteger()
        ServerPrewarmer(CountingApi(calls, fail = true), scope) { 0L }.prewarm()
        assertEquals(1, calls.get())
    }
}
