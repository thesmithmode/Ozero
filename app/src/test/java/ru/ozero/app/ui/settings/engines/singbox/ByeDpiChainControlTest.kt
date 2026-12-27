package ru.ozero.app.ui.settings.engines.singbox

import org.junit.jupiter.api.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ByeDpiChainControlTest {
    @Test
    fun initialStateKeepsSavedChainVisibleAndDisablesChangesUntilSettingsLoad() {
        val state = initialByeDpiChainState()
        assertTrue(state.available)
        assertFalse(state.idle)
        assertFalse(canChangeByeDpiChain(true, state.available, state.idle))
    }

    @Test
    fun enablingRequiresBothEnginesAndIdleTunnel() {
        assertFalse(canChangeByeDpiChain(true, available = false, idle = true))
        assertFalse(canChangeByeDpiChain(true, available = true, idle = false))
        assertTrue(canChangeByeDpiChain(true, available = true, idle = true))
    }

    @Test
    fun missingEnginesCanStillBeDisabledAfterTunnelStops() {
        assertTrue(canChangeByeDpiChain(false, available = false, idle = true))
        assertFalse(canChangeByeDpiChain(false, available = false, idle = false))
    }
}
