package ru.ozero.desktop

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime.PolicySession
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.core.DesktopVpnController.State
import ru.ozero.desktop.vpn.core.KaringHandover
import ru.ozero.desktop.vpn.routing.DesktopRoutingAction
import ru.ozero.desktop.vpn.routing.DesktopRoutingPolicy

internal class DesktopTakeoverActionRevalidationTest : MainDesktopActionFixture() {
    @Test
    fun `manual consent applies only to first attempted engine`() {
        val manual = DesktopHandoverConsent(true)
        assertTrue(manual.consume())
        assertFalse(manual.consume())
        assertFalse(manual.consume())

        val automatic = DesktopHandoverConsent(false)
        assertFalse(automatic.consume())
        assertFalse(automatic.consume())
    }

    @Test
    fun `manual takeover revalidates the selected engine before sending a command`() {
        with(desktop) {
            userPreferences = userPreferences.copy(
                manualEngineId = "OPERA",
                operaServerAddress = "node.example,192.0.2.1:443",
            )
            val reads = AtomicInteger()
            val commands = AtomicInteger()
            karingHandover = KaringHandover(
                linuxPreflight = null,
                snapshot = {
                    if (reads.incrementAndGet() == 1) {
                        userPreferences = userPreferences.copy(operaServerAddress = null)
                    }
                    setOf(DesktopVpnRouteOwner("Karing", "Karing"))
                },
                send = {
                    commands.incrementAndGet()
                    false
                },
                windows = { true },
                windowsOwnerVerified = { true },
            )
            assertNull(karingStartupSetupFailure("OPERA"))

            connectDesktopEngine()
            awaitUi { !autoConnectPending && profileError != null }

            assertEquals(1, reads.get())
            assertEquals(0, commands.get())
            assertTrue(checkNotNull(profileError).contains(checkNotNull(karingStartupSetupFailure("OPERA"))))
            assertNull(policyRuntime.currentPolicySession)
            assertFalse(handoverRetryInProgress)
        }
    }

    @Test
    fun `automatic selection and manual selection report missing setup without touching takeover`() {
        with(desktop) {
            val reads = AtomicInteger()
            karingHandover = KaringHandover(
                linuxPreflight = null,
                snapshot = {
                    reads.incrementAndGet()
                    error("Unexpected route inspection")
                },
                send = { error("Unexpected Karing command") },
                windows = { true },
                windowsOwnerVerified = { true },
            )
            userPreferences = userPreferences.copy(manualEngineId = "OPERA", operaServerAddress = null)
            connectDesktopEngine()
            assertFalse(autoConnectPending)
            assertEquals(manualEngineSetupMessage("OPERA"), profileError)

            userPreferences = userPreferences.copy(
                manualEngineId = null,
                engineAutoPriority = listOf("OPERA", "MASQUE"),
            )
            autoConnectDesktopEngine()
            awaitUi { !autoConnectPending && profileError != null }

            assertEquals(0, reads.get())
            assertNull(policyRuntime.currentPolicySession)
            assertNull(handoverPrompt)
        }
    }

    @Test
    fun `cancelling manual connection during route inspection never sends a takeover command`() {
        with(desktop) {
            userPreferences = userPreferences.copy(
                manualEngineId = "OPERA",
                operaServerAddress = "node.example,192.0.2.1:443",
            )
            val inspecting = CountDownLatch(1)
            val release = CountDownLatch(1)
            val commands = AtomicInteger()
            karingHandover = KaringHandover(
                linuxPreflight = null,
                snapshot = {
                    inspecting.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                    // Keep the real engine unconfigured even if cancellation is ignored.
                    userPreferences = userPreferences.copy(operaServerAddress = null)
                    setOf(DesktopVpnRouteOwner("Karing", "Karing"))
                },
                send = {
                    commands.incrementAndGet()
                    false
                },
                windows = { true },
                windowsOwnerVerified = { true },
            )
            try {
                connectDesktopEngine()
                assertTrue(inspecting.await(5, TimeUnit.SECONDS))
                assertTrue(autoConnectCoordinator.cancel())
            } finally {
                release.countDown()
            }
            awaitUi { !autoConnectPending }
            assertNull(profileError)
            assertEquals(0, commands.get())
            assertNull(policyRuntime.currentPolicySession)
        }
    }

    @Test
    fun `automatic connection blocks when the previous session cannot stop`() {
        with(desktop) {
            userPreferences = userPreferences.copy(manualEngineId = null, engineAutoPriority = listOf("OPERA"))
            userPreferences = userPreferences.copy(operaServerAddress = "node.example,192.0.2.1:443")
            val stops = AtomicInteger()
            switchSessionsByOwner["POLICY"] = DesktopEngineSwitch.Session(
                readState = { State.VERIFIED },
                cancelStart = { error("Session has already started") },
                stop = {
                    stops.incrementAndGet()
                    userPreferences = userPreferences.copy(operaServerAddress = null)
                },
            )
            autoConnectDesktopEngine()
            awaitUi { !autoConnectPending && profileError != null }

            assertEquals("Не удалось отключить прежний VPN-сеанс. Повторите отключение.", profileError)
            assertEquals(1, stops.get())
            assertNull(policyRuntime.currentPolicySession)
        }
    }

    @Test
    fun `cancelling automatic connection while stopping the previous session does not start a new one`() {
        with(desktop) {
            userPreferences = userPreferences.copy(
                manualEngineId = null,
                engineAutoPriority = listOf("OPERA"),
                operaServerAddress = "node.example,192.0.2.1:443",
            )
            val stopping = CountDownLatch(1)
            val release = CompletableDeferred<Unit>()
            val state = AtomicReference(State.VERIFIED)
            switchSessionsByOwner["POLICY"] = DesktopEngineSwitch.Session(
                readState = state::get,
                cancelStart = { error("Session has already started") },
                stop = {
                    stopping.countDown()
                    release.await()
                    // Prevent a real start if the cancellation path regresses.
                    userPreferences = userPreferences.copy(operaServerAddress = null)
                    state.set(State.STOPPED)
                },
            )
            try {
                autoConnectDesktopEngine()
                assertTrue(stopping.await(5, TimeUnit.SECONDS))
                assertTrue(autoConnectCoordinator.cancel())
            } finally {
                release.complete(Unit)
            }
            awaitUi { !autoConnectPending }
            assertNull(profileError)
            assertEquals(State.STOPPED, state.get())
            assertNull(policyRuntime.currentPolicySession)
        }
    }

    @Test
    fun `a confirmed route cannot yield a replacement session for the same engine`() = runBlocking {
        val policy = DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, emptyList())
        val original = PolicySession(policy, "opera", "1.1.1.1")
        val replacement = PolicySession(policy, "opera", "1.1.1.1")
        val snapshot = DesktopProxyConnection.Snapshot(State.VERIFIED, false, false, "opera", null)
        var current = original
        var yields = 0
        val foreign = DesktopVpnRouteOwner("tun-other", "Other VPN")
        val routes = ArrayDeque(listOf(emptySet(), setOf(foreign), setOf(foreign), setOf(foreign)))
        val monitor = DesktopVpnTakeoverMonitor(
            snapshot = { routes.removeFirst() },
            pause = { current = replacement },
            isCurrentOwner = {
                current === original && policyTakeoverOwner(snapshot, current, original) == "policy:opera"
            },
            onTakeover = { yields++ },
        )

        monitor.onNetworkChange()
        monitor.onNetworkChange()
        monitor.onNetworkChange()

        assertEquals(0, yields)
        assertEquals(0, routes.size)
        assertEquals("policy:opera", policyTakeoverOwner(snapshot, replacement, original))
    }
}
