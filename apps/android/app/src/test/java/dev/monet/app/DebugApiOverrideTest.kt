package dev.monet.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DebugApiOverrideTest {
    @Test
    fun `fake and local map to overrides`() {
        assertEquals(DebugApiOverride.FAKE, debugApiOverride("fake"))
        assertEquals(DebugApiOverride.LOCAL, debugApiOverride("local"))
    }

    @Test
    fun `anything else does nothing`() {
        assertNull(debugApiOverride("x"))
        assertNull(debugApiOverride(""))
        assertNull(debugApiOverride(null))
    }
}
