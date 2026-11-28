package dev.monet.app.core.network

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
}
