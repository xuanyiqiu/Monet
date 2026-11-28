package dev.monet.app.core.network

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DegradedTest {
    private val good = runBlocking { FakeMonetApi(latencyMs = 0).annotate(AnnotateRequest(text = "你好", targetLang = Lang.EN)) }.copy(translation = "Hello")

    @Test
    fun `blank translation is degraded`() {
        assertTrue(isDegraded(good.copy(translation = "")))
        assertTrue(isDegraded(good.copy(translation = "  ")))
    }

    @Test
    fun `a translated annotation is not degraded`() {
        assertFalse(isDegraded(good))
    }
}
