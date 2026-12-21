package ru.ozero.desktop

import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.byedpi.ByeDpiDesktopCapabilities
import ru.ozero.desktop.engines.fptn.FptnDesktopConnection
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime
import ru.ozero.desktop.engines.singbox.SingboxDesktopConnection
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopConnection
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopHostAdapter
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.settings.DesktopLogStore
import ru.ozero.desktop.settings.DesktopRoutingPolicyStore
import ru.ozero.desktop.settings.DesktopTrafficStatsStore
import ru.ozero.desktop.vpn.core.DesktopAutoConnectCoordinator
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.KaringHandover
import ru.ozero.desktop.vpn.core.cancelKaringHandover
import ru.ozero.desktop.vpn.linux.LinuxDesktopVpnRuntime

internal class MainKaringHandoverIntegrationTest : MainOrchestrationFixture() {
    private val route = DesktopVpnRouteOwner("tun0", "tun0")
    private val verifiedRoute = route.copy(displayName = "karing")
    private val events = CopyOnWriteArrayList<String>()

    private fun state(): DesktopAppState {
        val policy = DesktopRoutingPolicyStore()
        val fptn = FptnDesktopConnection.forTesting(
            tunInterfaceExists = { true },
            resolveServerIpv4 = { error("Unexpected DNS lookup") },
            runnerStarter = { _, _, _, _, mode ->
                check(mode == FptnDesktopConnection.RoutingMode.EGRESS_ONLY)
                events += "start"
                throw IOException("Synthetic startup failure")
            },
        )
        return DesktopAppState(
            SingboxDesktopConnection(), DesktopWarpConnection(), LinuxDesktopVpnRuntime(), fptn,
            DesktopTrafficStatsStore(), DesktopAutoConnectCoordinator(),
            UrnetworkDesktopConnection(UrnetworkDesktopHostAdapter(home.resolve("urnetwork"), "desktop-test")),
            DesktopPolicyRuntime(policy) { error("Unexpected policy start") }, policy, DesktopLogStore(),
            DesktopAppNavigationState(), false, ByeDpiDesktopCapabilities(false, false, false, "Offline"),
        ).apply {
            coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        }
    }

    private fun DesktopAppState.closeState() {
        runBlocking { coroutineScope.coroutineContext.job.cancelAndJoin() }
        autoConnectCoordinator.close()
        policyRuntime.stopAndClose()
        connection.stopAndClose()
        warpConnection.stopAndClose()
        byeDpiRuntime.close()
        fptnConnection.stopAndClose()
        urNetworkConnection.stopAndClose()
    }

    @Test
    fun `manual tunnel waits for consecutive release observations and restores Karing after safe failure`() {
        saveLocalFptnToken()
        val state = state()
        val observations = AtomicInteger()
        val restored = AtomicBoolean()
        val lastObserved = AtomicReference(setOf(route))
        val routes = listOf(setOf(route), setOf(route), emptySet(), setOf(route), emptySet(), emptySet(), emptySet())
        state.karingHandover = KaringHandover(
            linuxPreflight = {
                events += "verify"
                verifiedRoute.takeIf { route in lastObserved.get() }
            },
            snapshot = {
                val index = observations.getAndIncrement()
                events += "observe:$index"
                val observed = if (restored.get()) {
                    setOf(route)
                } else {
                    routes.getOrNull(index) ?: error("Unexpected route observation $index")
                }
                lastObserved.set(observed)
                observed
            },
            send = { connect ->
                events += if (connect) "connect" else "disconnect"
                if (connect) {
                    restored.set(true)
                }
                true
            },
            windows = { false },
            pause = {},
            restorePause = {},
        )
        try {
            val result = state.startDesktopEngine("FPTN").get(5, TimeUnit.SECONDS)
            assertEquals(DesktopEngineStartOutcome.Failed(true, "Не удалось запустить FPTN."), result)
            assertEquals(
                listOf(
                    "observe:0", "verify", "observe:1", "verify", "disconnect", "observe:2", "observe:3",
                    "observe:4", "observe:5", "start", "observe:6", "connect", "observe:7", "verify",
                ),
                events.toList(),
            )
            assertNull(state.policyRuntime.currentPolicySession)
        } finally {
            state.closeState()
        }
    }

    @Test
    fun `cancellation after dispatch restores Karing without starting the tunnel`() {
        saveLocalFptnToken()
        val state = state()
        val observations = AtomicInteger()
        val restored = AtomicBoolean()
        val lastObserved = AtomicReference(setOf(route))
        state.karingHandover = KaringHandover(
            linuxPreflight = { verifiedRoute.takeIf { route in lastObserved.get() } },
            snapshot = {
                val observed = if (restored.get() || observations.getAndIncrement() < 2) setOf(route) else emptySet()
                lastObserved.set(observed)
                observed
            },
            send = { connect ->
                events += if (connect) "connect" else "disconnect"
                if (connect) restored.set(true)
                if (!connect) check(cancelKaringHandover("FPTN"))
                true
            },
            windows = { false },
            pause = {},
            restorePause = {},
        )
        try {
            assertEquals(DesktopEngineStartOutcome.Cancelled, state.startDesktopEngine("FPTN").get(5, TimeUnit.SECONDS))
            assertEquals(listOf("disconnect", "connect"), events.toList())
            assertNull(state.policyRuntime.currentPolicySession)
            assertFalse(cancelKaringHandover("FPTN"))
        } finally {
            state.closeState()
        }
    }

    @Test
    fun `automatic attempts and missing manual configuration leave Karing untouched`() {
        saveLocalFptnToken()
        val state = state()
        state.karingHandover = KaringHandover(
            linuxPreflight = { error("Unexpected preflight") },
            snapshot = { error("Unexpected route inspection") },
            send = { error("Unexpected Karing command") },
            windows = { false },
            pause = {},
            restorePause = {},
        )
        try {
            assertEquals(
                DesktopEngineStartOutcome.Failed(true, "Не удалось запустить FPTN."),
                state.startDesktopEngineAttempt("FPTN", false).get(5, TimeUnit.SECONDS),
            )
            state.fptnToken = null
            assertEquals(
                DesktopEngineStartOutcome.Failed(true, "Импортируйте токен и выберите сервер FPTN перед подключением."),
                state.startDesktopEngine("FPTN").get(5, TimeUnit.SECONDS),
            )
            assertEquals(
                DesktopEngineStartOutcome.Failed(true, "Добавьте конфигурацию MasterDNS перед подключением."),
                state.startDesktopEngine("MASTERDNS").get(5, TimeUnit.SECONDS),
            )
            assertEquals(listOf("start"), events.toList())
            assertNull(state.policyRuntime.currentPolicySession)
        } finally {
            state.closeState()
        }
    }

    @Test
    fun `standalone Linux ByeDPI requires a system tunnel only with full tunnel support`() {
        assertTrue(requiresDesktopSystemVpn("BYEDPI", null, linux = true, byeDpiFullTunnelAvailable = true))
        assertFalse(requiresDesktopSystemVpn("BYEDPI", null, linux = true, byeDpiFullTunnelAvailable = false))
        assertFalse(requiresDesktopSystemVpn("BYEDPI", null, linux = false, byeDpiFullTunnelAvailable = true))
        assertTrue(requiresDesktopSystemVpn("BYEDPI", "byedpi-singbox", linux = true, byeDpiFullTunnelAvailable = true))
    }
}
