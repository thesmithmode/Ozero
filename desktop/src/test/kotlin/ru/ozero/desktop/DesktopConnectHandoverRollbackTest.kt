package ru.ozero.desktop

import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.KaringHandover
import ru.ozero.desktop.vpn.core.cancelKaringHandover

internal class DesktopConnectHandoverRollbackTest : MainDesktopActionFixture() {
    private val events = CopyOnWriteArrayList<String>()
    private val route = DesktopVpnRouteOwner("tun0", "karing", 7)
    private val routeActive = AtomicBoolean(true)
    private var pendingCleanup = false
    private val standaloneStarts = AtomicInteger()
    private val egressStarts = AtomicInteger()

    private fun failedStart(): DesktopWarpConnection.StartupOutcome {
        events += "start"
        return DesktopWarpConnection.StartupOutcome.Failed(
            IOException("offline"),
            if (pendingCleanup) AutoCloseable { events += "cleanup" } else null,
        )
    }

    private val warp = DesktopWarpConnection(
        startupOutcomeProvider = { _, _ ->
            standaloneStarts.incrementAndGet()
            failedStart()
        },
        egressStartupOutcomeProvider = { _, _ ->
            egressStarts.incrementAndGet()
            failedStart()
        },
    )

    private fun assertStartupPath() {
        val standalone = desktop.isWindowsStandaloneWarpAttempt("WARP")
        assertEquals(if (standalone) 1 else 0, standaloneStarts.get())
        assertEquals(if (standalone) 0 else 1, egressStarts.get())
    }

    override fun createWarpConnection() = warp

    private fun configureHandover(onDisconnect: () -> Unit = {}) {
        val slot = localWarpSlot("Selected")
        desktop.warpProfiles = listOf(slot)
        desktop.preferredWarpProfileId = slot.id
        desktop.warpRuntimeSupport = windowsWarpSupport(serviceAvailable = true)
        desktop.takeoverRouteSnapshot = { if (routeActive.get()) setOf(route) else emptySet() }
        desktop.karingHandover = KaringHandover(
            linuxPreflight = { route.takeIf { routeActive.get() } },
            snapshot = { if (routeActive.get()) setOf(route) else emptySet() },
            send = { connect ->
                events += if (connect) "connect" else "disconnect"
                routeActive.set(connect)
                if (!connect) onDisconnect()
                true
            },
            windows = { false },
            pause = {},
            restorePause = {},
        )
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `failed egress restores Karing only after complete cleanup`(leasePending: Boolean) {
        pendingCleanup = leasePending
        configureHandover()
        val result = desktop.startDesktopEngineAttempt("WARP", true).get(5, TimeUnit.SECONDS)
        assertTrue(result is DesktopEngineStartOutcome.Failed)
        assertEquals(!leasePending, (result as DesktopEngineStartOutcome.Failed).cleanupComplete)
        assertEquals(!leasePending, routeActive.get())
        assertEquals(
            if (leasePending) listOf("disconnect", "start") else listOf("disconnect", "start", "connect"),
            events.toList(),
        )
        assertNull(desktop.policyRuntime.currentPolicySession)
        assertFalse(cancelKaringHandover("WARP"))
        assertStartupPath()
    }

    @Test
    fun `cancellation after disconnect restores Karing without starting egress`() {
        configureHandover { check(cancelKaringHandover("WARP")) }
        assertEquals(
            DesktopEngineStartOutcome.Cancelled,
            desktop.startDesktopEngineAttempt("WARP", true).get(5, TimeUnit.SECONDS),
        )
        assertEquals(listOf("disconnect", "connect"), events.toList())
        assertTrue(routeActive.get())
        assertNull(desktop.policyRuntime.currentPolicySession)
        assertFalse(cancelKaringHandover("WARP"))
    }

    @Test
    fun `unavailable route inspection prevents egress and does not send commands`() {
        configureHandover()
        desktop.karingHandover = KaringHandover(
            linuxPreflight = { throw IOException("offline") },
            snapshot = { setOf(route) },
            send = { error("Unexpected Karing command") },
            windows = { false },
            pause = {},
            restorePause = {},
        )
        val result = desktop.startDesktopEngineAttempt("WARP", true).get(5, TimeUnit.SECONDS)
        assertTrue(result is DesktopEngineStartOutcome.Failed && result.cleanupComplete)
        assertTrue(events.isEmpty())
        assertNull(desktop.policyRuntime.currentPolicySession)
    }

    @Test
    fun `first Connect attempt does not disconnect Karing before consent`() {
        pendingCleanup = false
        configureHandover()
        val result = desktop.startDesktopEngine("WARP").get(5, TimeUnit.SECONDS)
        assertTrue(result is DesktopEngineStartOutcome.Failed)
        assertEquals(listOf("start"), events.toList())
        assertTrue(routeActive.get())
        assertStartupPath()
    }
}
