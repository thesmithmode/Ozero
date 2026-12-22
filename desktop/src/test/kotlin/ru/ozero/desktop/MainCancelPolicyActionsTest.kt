package ru.ozero.desktop

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.engines.byedpi.ByeDpiDesktopCapabilities
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntimeTestTarget
import ru.ozero.desktop.engines.singbox.PolicyTunTargetFactory
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.core.DesktopVpnController.State

internal class MainCancelPolicyActionsTest : MainDesktopActionFixture() {
    override val capabilities = ByeDpiDesktopCapabilities(true, true, true, "")

    @ParameterizedTest
    @ValueSource(strings = ["SINGBOX", "OPERA", "URNETWORK", "BYEDPI", "FPTN"])
    fun `a pending policy is cancelled and releases its target before engine activation`(id: String) {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val owner = if (id == "BYEDPI") "byedpi-singbox" else id.lowercase()
        val target = DesktopPolicyRuntimeTestTarget(owner, 24001, mutableListOf())
        val factory = PolicyTunTargetFactory(owner) {
            entered.countDown()
            try {
                check(release.await(10, TimeUnit.SECONDS))
            } catch (_: InterruptedException) {
                check(release.await(10, TimeUnit.SECONDS))
            }
            target
        }
        val attempt = desktop.policyRuntime.startTargets(emptyList(), false, listOf(factory))
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertTrue(desktop.cancelEngineStart(id))
        } finally {
            release.countDown()
        }
        assertEquals(DesktopProxyConnection.StartOutcome.Cancelled, attempt.get(5, TimeUnit.SECONDS))
        assertEquals(1, target.closeCount.get())
        assertNull(desktop.policyRuntime.currentPolicySession)
        assertFalse(desktop.cancelEngineStart(id))
    }

    @ParameterizedTest
    @ValueSource(strings = ["SINGBOX", "OPERA", "URNETWORK", "BYEDPI", "FPTN", "WARP"])
    fun `cancelling during cleanup prevents the selected engine and its fallback from starting`(id: String) {
        saveLocalFptnToken()
        with(desktop) {
            profile = SingboxDesktopProfile.parse(cachedSource("Local").profiles.first().profileJson)
            warpRuntimeSupport = windowsWarpSupport(serviceAvailable = true)
            userPreferences = userPreferences.copy(
                operaServerAddress = "node.example,192.0.2.1:443",
                urNetworkTermsAccepted = true,
                engineAutoPriority = listOf(id, "OPERA").distinct(),
            )
            val accepted = AtomicBoolean()
            val entered = AtomicBoolean()
            switchSessionsByOwner["POLICY"] = DesktopEngineSwitch.Session(
                readState = {
                    if (entered.compareAndSet(false, true)) accepted.set(autoConnectCoordinator.cancel())
                    State.STOPPED
                },
                cancelStart = { error("No active start") },
                stop = { error("No active session") },
            )
            val generation = desktopIpMetadataRequestGeneration.get()
            connectDesktopEngine()
            awaitUi { !autoConnectPending }
            assertTrue(accepted.get())
            assertFalse(autoConnectCoordinator.cancel())
            assertEquals(generation + 1L, desktopIpMetadataRequestGeneration.get())
            assertNull(warpFirstConnectCancellation.get())
            assertNull(policyRuntime.currentPolicySession)
            assertNull(profileError)
        }
    }

    @Test
    fun `WARP first connect cancelled while cleaning up never requests registration`() {
        with(desktop) {
            warpRuntimeSupport = windowsWarpSupport(serviceAvailable = true)
            val cancelled = AtomicBoolean()
            switchSessionsByOwner["POLICY"] = DesktopEngineSwitch.Session(
                readState = {
                    if (!cancelled.get()) cancelled.set(cancelWarpConnect())
                    State.STOPPED
                },
                cancelStart = { error("No active start") },
                stop = { error("No active session") },
            )
            assertEquals(DesktopEngineStartOutcome.Cancelled, startDesktopEngine("WARP").get(5, TimeUnit.SECONDS))
            assertTrue(cancelled.get())
            assertNull(warpFirstConnectCancellation.get())
            assertNull(warpRegistrationJob)
            assertFalse(warpRegistrationInProgress)
            assertTrue(warpProfiles.isEmpty())
        }
    }

    @Test
    fun `WARP cancellation during route snapshot prevents registration`() {
        with(desktop) {
            warpRuntimeSupport = windowsWarpSupport(serviceAvailable = true)
            val cancelled = AtomicBoolean()
            takeoverRouteSnapshot = {
                cancelled.set(cancelWarpConnect())
                emptySet()
            }
            assertEquals(DesktopEngineStartOutcome.Cancelled, startDesktopEngine("WARP").get(5, TimeUnit.SECONDS))
            assertTrue(cancelled.get())
            assertNull(warpRegistrationJob)
            assertFalse(warpRegistrationInProgress)
            assertTrue(warpProfiles.isEmpty())
        }
    }
}
