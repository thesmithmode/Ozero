package ru.ozero.desktop

import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopRouteConflictPrompt
import ru.ozero.desktop.vpn.core.DesktopVpnHandoverManager
import ru.ozero.desktop.vpn.core.KaringHandover

internal class DesktopWarpHandoverCancellationTest : MainDesktopActionFixture() {
    private val route = DesktopVpnRouteOwner("tun0", "karing", 7)
    private val active = AtomicBoolean(true)
    private val events = CopyOnWriteArrayList<String>()
    private val starting = CountDownLatch(1)
    private val networkChecks = AtomicInteger()
    private val release = CompletableFuture<DesktopWarpConnection.StartupOutcome>()

    override fun createWarpConnection() = DesktopWarpConnection(
        startupOutcomeProvider = { _, _ -> startWarp() },
        egressStartupOutcomeProvider = { _, _ -> startWarp() },
    )

    private fun startWarp(): DesktopWarpConnection.StartupOutcome {
        events += "warp"
        starting.countDown()
        return release.get(10, TimeUnit.SECONDS)
    }

    private fun routes() = if (active.get()) setOf(route) else emptySet()

    private fun configureHandover() {
        val slot = localWarpSlot("Offline")
        desktop.warpProfiles = listOf(slot)
        desktop.preferredWarpProfileId = slot.id
        desktop.warpRuntimeSupport = windowsWarpSupport(serviceAvailable = true)
        desktop.physicalNetwork = {
            networkChecks.incrementAndGet()
            listOf("fixture-network")
        }
        desktop.takeoverRouteSnapshot = ::routes
        desktop.karingHandover = KaringHandover(
            linuxPreflight = { route.takeIf { active.get() } },
            snapshot = ::routes,
            send = { connect ->
                events += if (connect) "restore" else "disconnect"
                active.set(connect)
                true
            },
            windows = { false },
            pause = {},
        )
        desktop.policyProbe = DesktopPolicyProbe {
            events += "probe"
            error("Cancelled WARP cannot reach verification")
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["no-lease", "released", "retained"])
    fun `cancellation during WARP startup cleans up without restarting Karing`(cleanup: String) {
        configureHandover()
        val prompt = DesktopRouteConflictPrompt(
            "WARP", route.interfaceName, "karing", DesktopVpnHandoverManager.KARING,
            observedRoute = route,
            remainingAutoPriority = listOf("WARP"),
        )
        val retry = desktop.retryDesktopHandover(prompt)
        try {
            assertTrue(starting.await(5, TimeUnit.SECONDS))
            assertTrue(networkChecks.get() >= 2)
            assertEquals(listOf("disconnect", "warp"), events.toList())
            assertTrue(desktop.autoConnectCoordinator.cancel())
        } finally {
            val pending = if (cleanup == "no-lease") null else pendingLease(cleanup == "retained")
            release.complete(DesktopWarpConnection.StartupOutcome.Failed(CancellationException(), pending))
        }
        val result = retry.get(5, TimeUnit.SECONDS)
        awaitUi { !autoConnectPending }
        assertNull(desktop.policyRuntime.currentPolicySession)
        assertEquals(cleanup == "retained", desktop.warpConnection.snapshot().sessionPresent)
        if (cleanup == "retained") {
            assertTrue(result is DesktopEngineStartOutcome.Failed && !result.cleanupComplete)
            assertEquals(listOf("disconnect", "warp", "cleanup"), events.toList())
        } else {
            assertEquals(DesktopEngineStartOutcome.Cancelled, result)
            val closed = if (cleanup == "released") listOf("cleanup") else emptyList()
            assertEquals(listOf("disconnect", "warp") + closed, events.toList())
        }
        assertFalse(active.get())
    }

    private fun pendingLease(retained: Boolean): AutoCloseable {
        val failOnce = AtomicBoolean(retained)
        return AutoCloseable {
            events += "cleanup"
            if (failOnce.getAndSet(false)) throw IOException("Lease retained")
        }
    }
}
