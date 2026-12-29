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
import ru.ozero.desktop.engines.masque.MasqueProfile
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime.PolicySession
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopRouteConflictPrompt
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.core.DesktopVpnController.State
import ru.ozero.desktop.vpn.core.DesktopVpnHandoverManager
import ru.ozero.desktop.vpn.core.KaringHandover
import ru.ozero.desktop.vpn.routing.DesktopRoutingAction
import ru.ozero.desktop.vpn.routing.DesktopRoutingPolicy

internal class DesktopTakeoverActionRevalidationTest : MainDesktopActionFixture() {
    @Test
    fun `yield dispatch marks Linux leases before disconnecting only the selected owner`() {
        for (linux in listOf(false, true)) {
            for (owner in listOf("singbox", "warp")) {
                val calls = mutableListOf<String>()
                dispatchExternalVpnTakeover(
                    owner = owner,
                    session = null,
                    isLinux = linux,
                    isCurrentGeneration = { true },
                    markYield = { calls += "mark" },
                    disconnectPolicy = { _, _ -> error("Unexpected policy disconnect") },
                    disconnectSingbox = { calls += "singbox" },
                    disconnectOther = { calls += "other" },
                )
                val target = if (owner == "singbox") "singbox" else "other"
                val expected = (if (linux) listOf("mark") else emptyList()) + target
                assertEquals(expected, calls)
            }
        }
    }

    @Test
    fun `stale generation cannot yield a non policy connection`() {
        for (owner in listOf("singbox", "warp")) {
            dispatchExternalVpnTakeover(
                owner = owner,
                session = null,
                isLinux = true,
                isCurrentGeneration = { false },
                markYield = { error("Unexpected lease mark") },
                disconnectPolicy = { _, _ -> error("Unexpected policy disconnect") },
                disconnectSingbox = { error("Unexpected sing-box disconnect") },
                disconnectOther = { error("Unexpected disconnect") },
            )
        }
    }

    @Test
    fun `policy yield rechecks generation at disconnect and never marks a replacement lease`() {
        val policy = DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, emptyList())
        val session = PolicySession(policy, "opera", "1.1.1.1")
        for (linux in listOf(false, true)) {
            for (stillCurrent in listOf(false, true)) {
                val calls = mutableListOf<String>()
                var prepare: (() -> Boolean)? = null
                var current = true
                dispatchExternalVpnTakeover(
                    owner = "policy:opera",
                    session = session,
                    isLinux = linux,
                    isCurrentGeneration = { current },
                    markYield = { calls += "mark" },
                    disconnectPolicy = { selected, action ->
                        assertTrue(selected === session)
                        prepare = action
                    },
                    disconnectSingbox = { error("Unexpected sing-box disconnect") },
                    disconnectOther = { error("Unexpected other disconnect") },
                )
                assertTrue(calls.isEmpty())
                current = stillCurrent
                assertEquals(stillCurrent, checkNotNull(prepare)())
                assertEquals(if (stillCurrent && linux) listOf("mark") else emptyList<String>(), calls)
            }
        }
    }

    private fun DesktopAppState.configureMasqueForTakeover() {
        val profile = MasqueProfile.parse(
            """{"private_key":"synthetic-private-key","endpoint_pub_key":"synthetic-public-key",""" +
                """"endpoint_v4":"192.0.2.1","ipv4":"172.16.0.2",""" +
                """"ipv6":"2001:db8::2","id":"synthetic-account","access_token":"synthetic-access-token"}""",
        )
        masqueSettings = masqueSettings.copy(profile = profile)
    }

    @Test
    fun `manual takeover revalidates the selected engine before sending a command`() {
        with(desktop) {
            userPreferences = userPreferences.copy(
                manualEngineId = "MASQUE",
            )
            configureMasqueForTakeover()
            val reads = AtomicInteger()
            val commands = AtomicInteger()
            takeoverRouteSnapshot = { setOf(DesktopVpnRouteOwner("Karing", "Karing", 7)) }
            karingHandover = KaringHandover(
                linuxPreflight = null,
                snapshot = {
                    if (reads.incrementAndGet() == 1) {
                        masqueSettings = masqueSettings.copy(profile = null)
                    }
                    setOf(DesktopVpnRouteOwner("Karing", "Karing", 7))
                },
                send = {
                    commands.incrementAndGet()
                    false
                },
                windows = { true },
                windowsOwnerVerified = { true },
            )
            assertNull(karingStartupSetupFailure("MASQUE"))
            val prompt = DesktopRouteConflictPrompt(
                engineId = "MASQUE",
                interfaceName = "Karing",
                ownerName = "karing",
                handoverManager = DesktopVpnHandoverManager.KARING,
                observedRoute = DesktopVpnRouteOwner("Karing", "Karing", 7),
            )

            val result = retryDesktopHandover(prompt).get(5, TimeUnit.SECONDS)

            assertEquals(1, reads.get())
            assertEquals(0, commands.get())
            val failure = result as DesktopEngineStartOutcome.Failed
            assertTrue(failure.message.contains("MASQUE-профиль"))
            assertNull(policyRuntime.currentPolicySession)
            assertFalse(handoverRetryInProgress)
        }
    }

    @Test
    fun `automatic selection and manual selection report missing setup without touching takeover`() {
        with(desktop) {
            physicalNetwork = { listOf("fixture-network") }
            userPreferences = userPreferences.copy(languageTag = "ru")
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
            userPreferences = userPreferences.copy(manualEngineId = "SINGBOX")
            connectDesktopEngine()
            assertFalse(autoConnectPending)
            assertEquals(manualEngineSetupMessage("SINGBOX"), profileError)

            userPreferences = userPreferences.copy(
                manualEngineId = null,
                engineAutoPriority = listOf("SINGBOX", "MASQUE"),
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
                manualEngineId = "MASQUE",
            )
            configureMasqueForTakeover()
            val inspecting = CountDownLatch(1)
            val release = CountDownLatch(1)
            val commands = AtomicInteger()
            takeoverRouteSnapshot = { setOf(DesktopVpnRouteOwner("Karing", "Karing", 7)) }
            karingHandover = KaringHandover(
                linuxPreflight = null,
                snapshot = {
                    inspecting.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                    // Keep the real engine unconfigured even if cancellation is ignored.
                    masqueSettings = masqueSettings.copy(profile = null)
                    setOf(DesktopVpnRouteOwner("Karing", "Karing", 7))
                },
                send = {
                    commands.incrementAndGet()
                    false
                },
                windows = { true },
                windowsOwnerVerified = { true },
            )
            val prompt = DesktopRouteConflictPrompt(
                engineId = "MASQUE",
                interfaceName = "Karing",
                ownerName = "karing",
                handoverManager = DesktopVpnHandoverManager.KARING,
                observedRoute = DesktopVpnRouteOwner("Karing", "Karing", 7),
            )
            try {
                val retry = retryDesktopHandover(prompt)
                assertTrue(inspecting.await(5, TimeUnit.SECONDS))
                assertTrue(cancelEngineStart("MASQUE"))
                release.countDown()
                assertEquals(DesktopEngineStartOutcome.Cancelled, retry.get(5, TimeUnit.SECONDS))
            } finally {
                release.countDown()
            }
            assertNull(profileError)
            assertEquals(0, commands.get())
            assertNull(policyRuntime.currentPolicySession)
        }
    }

    @Test
    fun `automatic connection blocks when the previous session cannot stop`() {
        with(desktop) {
            physicalNetwork = { listOf("fixture-network") }
            userPreferences = userPreferences.copy(languageTag = "ru")
            userPreferences = userPreferences.copy(manualEngineId = null, engineAutoPriority = listOf("MASQUE"))
            configureMasqueForTakeover()
            val stops = AtomicInteger()
            switchSessionsByOwner["POLICY"] = DesktopEngineSwitch.Session(
                readState = { State.VERIFIED },
                cancelStart = { error("Session has already started") },
                stop = {
                    stops.incrementAndGet()
                    masqueSettings = masqueSettings.copy(profile = null)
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
            physicalNetwork = { listOf("fixture-network") }
            userPreferences = userPreferences.copy(
                manualEngineId = null,
                engineAutoPriority = listOf("MASQUE"),
            )
            configureMasqueForTakeover()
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
                    masqueSettings = masqueSettings.copy(profile = null)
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
