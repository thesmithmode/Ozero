package ru.ozero.desktop.engines.byedpi

import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopByeDpiSettings
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.linux.LinuxHelperBrokerException

class ByeDpiDesktopStartTest {
    @Test
    fun `standalone start preserves structured authorization failure`() {
        val cause = LinuxHelperBrokerException("denied", errorCode = "POLKIT_CANCELLED")
        for (throws in listOf(false, true)) {
            val outcome = startStandaloneByeDpi(
                capabilities = availableCapabilities(),
                settings = DesktopByeDpiSettings(),
                bypassLan = false,
                connectRuntime = { _, _, _, _ ->
                    if (throws) throw IllegalStateException(cause)
                    DesktopVpnController.State.STARTING
                },
                startupCleanupComplete = { true },
                failure = { cause },
            ).get(5, TimeUnit.SECONDS) as DesktopEngineStartOutcome.Failed
            assertEquals("POLKIT_CANCELLED", outcome.errorCode)
        }
    }

    @Test
    fun `only an explicit chain preference and a configured profile select the chain`() {
        assertFalse(shouldUseByeDpiSingboxChain(profileConfigured = false, chainEnabled = false))
        assertFalse(shouldUseByeDpiSingboxChain(profileConfigured = true, chainEnabled = false))
        assertFalse(shouldUseByeDpiSingboxChain(profileConfigured = false, chainEnabled = true))
        assertTrue(shouldUseByeDpiSingboxChain(profileConfigured = true, chainEnabled = true))
    }

    @Test
    fun `standalone start rejects a platform without full tunnel support`() {
        var runtimeCalled = false
        val capabilities = ByeDpiDesktopCapabilities(
            runtimePlatformSupported = true,
            localSocksSupported = true,
            fullTunnelRoutingSupported = false,
            reason = "ByeDPI full-tunnel routing is unavailable",
        )

        val outcome = startStandaloneByeDpi(
            capabilities = capabilities,
            settings = DesktopByeDpiSettings(),
            bypassLan = false,
            connectRuntime = { _, _, _, _ ->
                runtimeCalled = true
                DesktopVpnController.State.ACTIVE_UNVERIFIED
            },
            startupCleanupComplete = { true },
            failure = { null },
        ).get(5, TimeUnit.SECONDS)

        assertEquals(DesktopEngineStartOutcome.Failed(true, capabilities.reason), outcome)
        assertFalse(runtimeCalled)
    }

    @Test
    fun `standalone start rejects invalid settings before launching runtime`() {
        var runtimeCalled = false
        val outcome = startStandaloneByeDpi(
            capabilities = availableCapabilities(),
            settings = DesktopByeDpiSettings(args = "unsupported-option"),
            bypassLan = false,
            connectRuntime = { _, _, _, _ ->
                runtimeCalled = true
                DesktopVpnController.State.ACTIVE_UNVERIFIED
            },
            startupCleanupComplete = { true },
            failure = { null },
        ).get(5, TimeUnit.SECONDS)

        assertEquals(
            DesktopEngineStartOutcome.Failed(true, "Параметры ByeDPI некорректны."),
            outcome,
        )
        assertFalse(runtimeCalled)
    }

    @Test
    fun `standalone start dispatches ByeDPI when no sing-box profile is selected`() {
        val dispatched = mutableListOf<Triple<String, String, Boolean>>()
        val ipv6Settings = mutableListOf<Boolean>()
        val outcome = startStandaloneByeDpi(
            capabilities = availableCapabilities(),
            settings = DesktopByeDpiSettings(),
            bypassLan = true,
            connectRuntime = { engineId, config, bypass, ipv6 ->
                dispatched += Triple(engineId, config, bypass)
                ipv6Settings += ipv6
                DesktopVpnController.State.ACTIVE_UNVERIFIED
            },
            startupCleanupComplete = { true },
            failure = { null },
        ).get(5, TimeUnit.SECONDS)

        assertEquals(DesktopEngineStartOutcome.Started, outcome)
        assertEquals(1, dispatched.size)
        assertEquals("byedpi", dispatched.single().first)
        assertEquals(true, dispatched.single().third)
        assertEquals(listOf(true), ipv6Settings)
        assertEquals(0, JSONObject(dispatched.single().second).getInt("socksPort"))
    }

    @Test
    fun `standalone start forwards IPv6 preference to the Linux route owner`() {
        var ipv6Enabled: Boolean? = null
        val outcome = startStandaloneByeDpi(
            capabilities = availableCapabilities(),
            settings = DesktopByeDpiSettings(),
            bypassLan = false,
            connectRuntime = { _, _, _, enabled ->
                ipv6Enabled = enabled
                DesktopVpnController.State.ACTIVE_UNVERIFIED
            },
            startupCleanupComplete = { true },
            failure = { null },
            ipv6Enabled = false,
        ).get(5, TimeUnit.SECONDS)

        assertEquals(DesktopEngineStartOutcome.Started, outcome)
        assertFalse(ipv6Enabled ?: true)
    }

    @Test
    fun `standalone start reports runtime failure with its cleanup status`() {
        val outcome = startStandaloneByeDpi(
            capabilities = availableCapabilities(),
            settings = DesktopByeDpiSettings(),
            bypassLan = false,
            connectRuntime = { _, _, _, _ -> throw IllegalStateException("runtime startup failed") },
            startupCleanupComplete = { false },
            failure = { IllegalStateException("cleanup lease remains active") },
        ).get(5, TimeUnit.SECONDS)

        val failed = assertInstanceOf(DesktopEngineStartOutcome.Failed::class.java, outcome)
        assertEquals(false, failed.cleanupComplete)
        assertEquals("cleanup lease remains active", failed.message)
    }

    @Test
    fun `runtime stopped state cancels standalone startup`() {
        val outcome = startStandaloneByeDpi(
            capabilities = availableCapabilities(),
            settings = DesktopByeDpiSettings(),
            bypassLan = false,
            connectRuntime = { _, _, _, _ -> DesktopVpnController.State.STOPPED },
            startupCleanupComplete = { true },
            failure = { null },
        ).get(5, TimeUnit.SECONDS)

        assertEquals(DesktopEngineStartOutcome.Cancelled, outcome)
    }

    @Test
    fun `runtime failure without a reason uses a safe startup fallback`() {
        val outcome = startStandaloneByeDpi(
            capabilities = availableCapabilities(),
            settings = DesktopByeDpiSettings(),
            bypassLan = false,
            connectRuntime = { _, _, _, _ -> DesktopVpnController.State.STARTING },
            startupCleanupComplete = { true },
            failure = { null },
        ).get(5, TimeUnit.SECONDS)

        assertEquals(
            DesktopEngineStartOutcome.Failed(true, "Не удалось запустить ByeDPI."),
            outcome,
        )
    }

    @Test
    fun `runtime exception without a message uses a safe startup fallback`() {
        val outcome = startStandaloneByeDpi(
            capabilities = availableCapabilities(),
            settings = DesktopByeDpiSettings(),
            bypassLan = false,
            connectRuntime = { _, _, _, _ -> throw IllegalStateException() },
            startupCleanupComplete = { true },
            failure = { null },
        ).get(5, TimeUnit.SECONDS)

        assertEquals(
            DesktopEngineStartOutcome.Failed(true, "Не удалось запустить ByeDPI."),
            outcome,
        )
    }

    private fun availableCapabilities() = ByeDpiDesktopCapabilities(
        runtimePlatformSupported = true,
        localSocksSupported = true,
        fullTunnelRoutingSupported = true,
        reason = "ready",
    )
}
