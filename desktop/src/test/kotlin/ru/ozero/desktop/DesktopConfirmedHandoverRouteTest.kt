package ru.ozero.desktop

import java.io.IOException
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopRouteConflictPrompt
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.core.DesktopVpnHandoverManager
import ru.ozero.desktop.vpn.core.KaringHandover
import ru.ozero.desktop.vpn.core.cancelKaringHandover

internal class DesktopConfirmedHandoverRouteTest {
    private val confirmed = DesktopVpnRouteOwner("tun0", "VPN A", 7)
    private val replacement = DesktopVpnRouteOwner("tun1", "VPN B", 8)

    @Test
    fun `only the observed owner can be handed over`() {
        assertEquals(confirmed, desktopObservedHandoverRoute("tun0", setOf(confirmed)))
        assertEquals(confirmed, desktopObservedHandoverRoute("tun0", setOf(confirmed, replacement)))
        assertEquals(confirmed, desktopConfirmedHandoverRoute(confirmed, setOf(confirmed)))
        assertNull(desktopConfirmedHandoverRoute(confirmed, setOf(replacement)))
        assertNull(desktopConfirmedHandoverRoute(confirmed, setOf(confirmed.copy(interfaceIndex = 8))))
        assertEquals(confirmed, desktopConfirmedHandoverRoute(confirmed, setOf(confirmed, replacement)))
        assertNull(desktopObservedHandoverRoute("tun0", setOf(confirmed, confirmed.copy(interfaceIndex = 8))))
        val granted = confirmed.copy(handoverManager = "systemd-wg-quick")
        assertEquals(granted, desktopConfirmedHandoverRoute(granted, setOf(confirmed)))
        assertNull(desktopConfirmedHandoverRoute(granted, setOf(confirmed.copy(interfaceIndex = 9))))
    }

    @Test
    fun `multiple routes never grant the helper consent to pick an arbitrary owner`() {
        val conflict = DesktopEngineStartOutcome.Failed(
            cleanupComplete = true,
            message = "Conflict",
            errorCode = "ROUTE_CONFLICT",
            conflictInterface = "tun0",
            conflictOwner = "Office",
            handoverManager = "network-manager",
        )
        val routes = setOf(confirmed, replacement)
        val prompt = checkNotNull(desktopObservedHandoverPrompt("WARP", conflict, routes))
        assertEquals(confirmed, prompt.observedRoute)
        assertFalse(prompt.canAutomaticallyHandover)
        val single = checkNotNull(desktopObservedHandoverPrompt("WARP", conflict, setOf(confirmed)))
        assertTrue(single.canAutomaticallyHandover)
        val karing = conflict.copy(conflictOwner = "karing", handoverManager = "karing")
        assertTrue(checkNotNull(desktopObservedHandoverPrompt("WARP", karing, routes)).canAutomaticallyHandover)
        val reused = routes + confirmed.copy(interfaceIndex = 18)
        assertFalse(checkNotNull(desktopObservedHandoverPrompt("WARP", karing, reused)).canAutomaticallyHandover)
    }

    @Test
    fun `unavailable or absent routes cannot authorize a handover`() {
        assertNull(desktopObservedHandoverRoute("tun0", null))
        assertNull(desktopObservedHandoverRoute("tun0", emptySet()))
        assertNull(desktopObservedHandoverRoute("tun0", setOf(confirmed.copy(interfaceIndex = null))))
        assertNull(desktopObservedHandoverRoute("", setOf(confirmed)))
        assertNull(desktopConfirmedHandoverRoute(confirmed, null))
        assertNull(desktopConfirmedHandoverRoute(confirmed, emptySet()))
    }

    @Test
    fun `conflict prompt retains only the original matching observation after cleanup`() {
        val conflict = DesktopEngineStartOutcome.Failed(
            cleanupComplete = true,
            message = "Conflict",
            errorCode = "ROUTE_CONFLICT",
            conflictInterface = "tun0",
            conflictOwner = "karing",
        )
        val prompt = desktopObservedHandoverPrompt("WARP", conflict, setOf(confirmed))
        assertEquals(confirmed, prompt?.observedRoute)
        assertNull(desktopObservedHandoverPrompt("WARP", conflict, setOf(replacement))?.observedRoute)
        assertNull(desktopObservedHandoverPrompt("WARP", conflict, null)?.observedRoute)
        assertNull(desktopObservedHandoverPrompt("WARP", conflict.copy(cleanupComplete = false), setOf(confirmed)))
    }
}

internal class DesktopConfirmedHandoverRetryTest : MainDesktopActionFixture() {
    private val original = DesktopVpnRouteOwner("tun0", "karing", 7)
    private val prompt = DesktopRouteConflictPrompt(
        engineId = "WARP",
        interfaceName = "tun0",
        ownerName = "karing",
        handoverManager = DesktopVpnHandoverManager.KARING,
        observedRoute = original,
    )

    @Test
    fun `missing original observation refuses retry without inspecting or sending commands`() {
        desktop.takeoverRouteSnapshot = { error("Unexpected route lookup") }
        val result = desktop.retryDesktopHandover(prompt.copy(observedRoute = null)).join()
        assertTrue(result is DesktopEngineStartOutcome.Failed && result.cleanupComplete)
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `manual handover retries cannot replace a pending or verified owner`(pending: Boolean) {
        configureRetry(original)
        desktop.autoConnectPending = pending
        if (!pending) {
            desktop.switchSessionsByOwner["CONNECTION"] = DesktopEngineSwitch.Session(
                readState = { DesktopVpnController.State.VERIFIED },
                cancelStart = { error("Unexpected cancellation") },
                stop = { error("Unexpected replacement") },
            )
        }
        val generation = desktop.desktopIpMetadataRequestGeneration.get()
        val automatic = desktop.retryDesktopHandover(prompt).get(5, TimeUnit.SECONDS)
        assertEquals(DesktopEngineStartOutcome.Rejected, automatic)
        assertEquals(
            DesktopEngineStartOutcome.Rejected,
            desktop.retryDesktopManualHandover(prompt).get(5, TimeUnit.SECONDS),
        )
        assertEquals(generation, desktop.desktopIpMetadataRequestGeneration.get())
        assertFalse(dispatched.get())
    }

    @Test
    fun `reused interface with a different index cannot be disconnected`() {
        configureRetry(original.copy(interfaceIndex = 8))
        val result = desktop.retryDesktopHandover(prompt).get(5, TimeUnit.SECONDS)
        assertTrue(result is DesktopEngineStartOutcome.Failed && result.cleanupComplete)
        assertTrue(routeActive.get())
        assertFalse(dispatched.get())
    }

    @Test
    fun `unknown or ambiguous routes cannot authorize a confirmed retry`() {
        configureRetry(original)
        val observations = listOf(
            null,
            emptySet(),
            setOf(original.copy(interfaceIndex = null)),
            setOf(original.copy(displayName = "other")),
        )
        for (observed in observations) {
            desktop.takeoverRouteSnapshot = { observed }
            val result = desktop.retryDesktopHandover(prompt).get(5, TimeUnit.SECONDS)
            assertEquals(
                DesktopEngineStartOutcome.Failed(
                    true,
                    "VPN изменился или его маршрут не удалось определить. Повторите подключение.",
                ),
                result,
            )
            assertTrue(routeActive.get())
            assertFalse(dispatched.get())
            assertNull(desktop.warpFirstConnectCancellation.get())
        }
    }

    @Test
    fun `a failed route inspection releases the attempt for a later retry`() {
        configureRetry(original)
        desktop.takeoverRouteSnapshot = { throw IOException("inspection failed") }
        val failure = assertThrows(ExecutionException::class.java) {
            desktop.retryDesktopHandover(prompt).get(5, TimeUnit.SECONDS)
        }
        assertTrue(failure.cause is IOException)
        assertNull(desktop.warpFirstConnectCancellation.get())
        assertFalse(dispatched.get())
        desktop.takeoverRouteSnapshot = { emptySet() }
        val retry = desktop.retryDesktopHandover(prompt).get(5, TimeUnit.SECONDS)
        assertTrue(retry is DesktopEngineStartOutcome.Failed && retry.cleanupComplete)
        assertTrue(routeActive.get())
        assertFalse(dispatched.get())
    }

    @Test
    fun `cancelling a matching retry leaves the confirmed VPN disconnected`() {
        configureRetry(original, cancelOnDisconnect = true)
        val result = desktop.retryDesktopHandover(prompt).get(5, TimeUnit.SECONDS)
        assertEquals(DesktopEngineStartOutcome.Cancelled, result)
        assertFalse(routeActive.get())
        assertTrue(dispatched.get())
        assertEquals(listOf(false), commands)
    }

    @Test
    fun `a route replaced between the app and handover snapshots is never disconnected`() {
        configureRetry(original)
        val replacement = original.copy(interfaceIndex = 8)
        desktop.karingHandover = KaringHandover(
            linuxPreflight = { replacement },
            snapshot = { setOf(replacement) },
            send = { error("Unexpected disconnect") },
            windows = { false },
            pause = {},
        )
        val result = desktop.retryDesktopHandover(prompt).get(5, TimeUnit.SECONDS)
        assertTrue(result is DesktopEngineStartOutcome.Failed && result.cleanupComplete)
    }

    @Test
    fun `matching handover can start after the confirmed route disconnects`() = runBlocking {
        val commands = mutableListOf<Boolean>()
        val handover = KaringHandover(
            linuxPreflight = { original.takeIf { routeActive.get() } },
            snapshot = { if (routeActive.get()) setOf(original) else emptySet() },
            send = { connect ->
                commands += connect
                routeActive.set(connect)
                true
            },
            windows = { false },
            pause = {},
        )
        val result = handover.start(consent = true, systemVpn = true, expectedRoute = original) {
            assertFalse(routeActive.get())
            DesktopEngineStartOutcome.Started
        }
        assertEquals(DesktopEngineStartOutcome.Started, result)
        handover.finish()
        assertEquals(listOf(false), commands)
    }

    private val routeActive = AtomicBoolean(true)
    private val dispatched = AtomicBoolean(false)
    private val commands = mutableListOf<Boolean>()

    private fun configureRetry(route: DesktopVpnRouteOwner, cancelOnDisconnect: Boolean = false) {
        val slot = localWarpSlot("Selected")
        desktop.warpProfiles = listOf(slot)
        desktop.preferredWarpProfileId = slot.id
        desktop.warpRuntimeSupport = windowsWarpSupport(serviceAvailable = true)
        desktop.takeoverRouteSnapshot = { if (routeActive.get()) setOf(route) else emptySet() }
        desktop.karingHandover = KaringHandover(
            linuxPreflight = { route.takeIf { routeActive.get() } },
            snapshot = { if (routeActive.get()) setOf(route) else emptySet() },
            send = { connect ->
                dispatched.set(true)
                commands += connect
                routeActive.set(connect)
                if (!connect && cancelOnDisconnect) check(cancelKaringHandover("WARP"))
                true
            },
            windows = { false },
            pause = {},
        )
    }
}
