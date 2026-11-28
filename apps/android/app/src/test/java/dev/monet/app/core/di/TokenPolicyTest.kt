package dev.monet.app.core.di

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TokenPolicyTest {
    @Test
    fun `https with a session uses the session token`() {
        assertEquals("sess", bearerToken("https://api.example.com", "sess", "dev:android"))
        assertEquals("sess", bearerToken("HTTPS://api.example.com", "sess", "dev:android"))
    }

    @Test
    fun `https without a session uses the dev token`() {
        assertEquals("dev:android", bearerToken("https://api.example.com", null, "dev:android"))
    }

    @Test
    fun `http never gets the session token even when signed in`() {
        assertEquals("dev:android", bearerToken("http://10.0.2.2:8000", "sess", "dev:android"))
        assertFalse(isSecureBaseUrl("http://10.0.2.2:8000"))
        assertTrue(isSecureBaseUrl(" https://x"))
    }
}
