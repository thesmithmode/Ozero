package ru.ozero.desktop.engines.byedpi

import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopByeDpiSettings
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopVpnController

class ByeDpiDesktopStartTest {
    @Test
    fun `standalone start dispatches ByeDPI when no sing-box profile is selected`() {
        val dispatched = mutableListOf<Triple<String, String, Boolean>>()
        val outcome = startStandaloneByeDpi(
            capabilities = availableCapabilities(),
            settings = DesktopByeDpiSettings(),
            bypassLan = true,
            connectRuntime = { engineId, config, bypass ->
                dispatched += Triple(engineId, config, bypass)
                DesktopVpnController.State.ACTIVE_UNVERIFIED
            },
            startupCleanupComplete = { true },
            failure = { null },
        ).get(5, TimeUnit.SECONDS)

        assertEquals(DesktopEngineStartOutcome.Started, outcome)
        assertEquals(1, dispatched.size)
        assertEquals("byedpi", dispatched.single().first)
        assertEquals(true, dispatched.single().third)
        assertEquals(0, JSONObject(dispatched.single().second).getInt("socksPort"))
    }

    @Test
    fun `standalone start reports runtime failure with its cleanup status`() {
        val outcome = startStandaloneByeDpi(
            capabilities = availableCapabilities(),
            settings = DesktopByeDpiSettings(),
            bypassLan = false,
            connectRuntime = { _, _, _ -> throw IllegalStateException("runtime startup failed") },
            startupCleanupComplete = { false },
            failure = { IllegalStateException("cleanup lease remains active") },
        ).get(5, TimeUnit.SECONDS)

        val failed = assertInstanceOf(DesktopEngineStartOutcome.Failed::class.java, outcome)
        assertEquals(false, failed.cleanupComplete)
        assertEquals("cleanup lease remains active", failed.message)
    }

    private fun availableCapabilities() = ByeDpiDesktopCapabilities(
        runtimePlatformSupported = true,
        localSocksSupported = true,
        fullTunnelRoutingSupported = true,
        reason = "ready",
    )
}
