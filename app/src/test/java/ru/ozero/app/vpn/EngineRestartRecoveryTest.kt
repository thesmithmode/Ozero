package ru.ozero.app.vpn

import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.app.vpn.EngineSettingsRestartObserver.Snapshot
import ru.ozero.app.vpn.EngineSettingsRestartObserver.Trigger
import ru.ozero.commonvpn.TunnelState
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.settings.GfVpnOptions
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.TrafficMode
import ru.ozero.shared.routing.RoutingConfigCodec
import ru.ozero.shared.routingui.RoutingConfig
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class EngineRestartRecoveryTest {
    private var state: TunnelState = TunnelState.Idle
    private val restarts = mutableListOf<Snapshot>()
    private val observer = EngineSettingsRestartObserver(emptyFlow(), { state }) { restarts.add(it) }
    private val initial = Snapshot(
        manualEngine = null,
        byedpiWinningArgs = null,
        byedpiUseUiMode = true,
        ipv6Enabled = false,
        trafficMode = TrafficMode.TUN,
        customDnsServers = emptyList(),
        engineAutoPriority = listOf(EngineId.WARP),
    )

    @Test
    fun gfVpnIgnoresUnrelatedChangesButReopensForTransportAndDnsChanges() = runTest {
        state = TunnelState.Connected(EngineId.GFVPN, 0)
        val active = initial.copy(engineAutoPriority = listOf(EngineId.GFVPN))
        val unrelated = active.copy(operaRegion = "AS", byedpiWinningArgs = "-S")
        observer.handle(Trigger(active, unrelated))
        assertTrue(restarts.isEmpty())
        val transport = unrelated.copy(gfVpnOptions = GfVpnOptions(transport = "H2"))
        val dns = transport.copy(customDnsServers = listOf("192.0.2.1"))
        val mode = dns.copy(trafficMode = TrafficMode.PROXY)
        observer.handle(Trigger(unrelated, transport))
        observer.handle(Trigger(transport, dns))
        observer.handle(Trigger(dns, mode))
        assertEquals(listOf(transport, dns, mode), restarts)
    }

    @Test
    fun routingEditsReachBothTheSelectedTunnelAndAnActiveAutomaticFallback() = runTest {
        val updatedRoutes = RoutingConfigCodec.toJson(RoutingConfig(privateDirect = false))
        for (engine in listOf(EngineId.WARP, EngineId.OPERA)) {
            state = TunnelState.Connected(engine, 1080)
            val manual = initial.copy(manualEngine = engine, engineAutoPriority = null)
            val fallback = initial.copy(engineAutoPriority = listOf(EngineId.FPTN, engine))
            for (before in listOf(manual, fallback)) {
                val changed = before.copy(routingConfigJson = updatedRoutes)
                val unrelated = changed.copy(byedpiWinningArgs = "ignored")
                val reset = unrelated.copy(routingConfigJson = null)
                observer.handle(Trigger(before, changed))
                observer.handle(Trigger(changed, unrelated))
                observer.handle(Trigger(unrelated, reset))
                assertEquals(listOf(changed, reset), restarts)
                restarts.clear()
            }
        }
    }

    @Test
    fun autoReevaluatesAConnectedEngineThatIsNoLongerEligibleEvenIfOnlyAnUnrelatedSettingChanged() = runTest {
        state = TunnelState.Connected(EngineId.WARP, 1080)
        for (eligible in listOf(listOf(EngineId.OPERA), emptyList(), null)) {
            val before = initial.copy(engineAutoPriority = eligible)
            val changed = before.copy(operaRegion = "AS")
            observer.handle(Trigger(before, changed))
            assertEquals(listOf(changed), restarts)
            restarts.clear()
        }
    }

    @Test
    fun startupSnapshotIsConsumedOnceEvenWhenDeferredTransitionArrivesAfterConnection() = runTest {
        val accepted = initial.copy(manualEngine = EngineId.OPERA, engineAutoPriority = null)
        state = TunnelState.Connecting(EngineId.OPERA)
        observer.handle(Trigger(initial, accepted))
        observer.handle(Trigger(initial, accepted))
        state = TunnelState.Connected(EngineId.OPERA, 19033)
        val stale = initial.copy(operaRegion = "AM")
        observer.handle(Trigger(stale, accepted))
        assertTrue(restarts.isEmpty())
        val pinned = accepted.copy(operaServerAddress = "server.example,192.0.2.1:443")
        val randomized = pinned.copy(operaSelection = "random")
        val ipv6 = randomized.copy(ipv6Enabled = true)
        observer.handle(Trigger(accepted, pinned))
        observer.handle(Trigger(pinned, randomized))
        observer.handle(Trigger(randomized, ipv6))
        observer.handle(Trigger(ipv6, accepted))
        assertEquals(listOf(pinned, randomized, ipv6, accepted), restarts)
    }

    @Test
    fun commandModeDebounceIgnoresUiOnlyEditsAndRestartsForTransportChange() = runTest {
        state = TunnelState.Connected(EngineId.BYEDPI, 19033)
        val active = SettingsModel(manualEngine = EngineId.BYEDPI, byedpiUseUiMode = false, byedpiWinningArgs = "-K")
        val ignored = active.copy(
            byedpiUiSettings = active.byedpiUiSettings.copy(splitPosition = 7),
            byedpiWinningArgs = "  -K ",
        )
        val changed = ignored.copy(ipv6Enabled = true)
        val source = EngineSettingsRestartObserver(flowOf(active, ignored, changed), { state }) { restarts.add(it) }
        val transition = source.triggers.toList().single()
        assertEquals("-K", transition.snapshot.byedpiWinningArgs)
        assertEquals(transition.previous.copy(ipv6Enabled = true), transition.snapshot)
        source.handle(transition)
        val ui = transition.snapshot.copy(byedpiUiSettings = ignored.byedpiUiSettings, byedpiUseUiMode = true)
        val changedUi = ui.copy(byedpiUiSettings = ui.byedpiUiSettings.copy(splitPosition = 3))
        source.handle(Trigger(ui, changedUi))
        val args = changedUi.copy(byedpiWinningArgs = "-S")
        source.handle(Trigger(changedUi, args))
        assertEquals(listOf(transition.snapshot, changedUi, args), restarts)
    }

    @Test
    fun onlyFirstMatchingSnapshotIsAcceptedDuringStartup() = runTest {
        state = TunnelState.Connecting(EngineId.GFVPN)
        val accepted = initial.copy(manualEngine = EngineId.GFVPN)
        val revised = accepted.copy(byedpiWinningArgs = "-S")
        observer.handle(Trigger(initial, accepted))
        assertTrue(restarts.isEmpty())
        observer.handle(Trigger(initial, revised))
        val noTarget = initial.copy(engineAutoPriority = null)
        observer.handle(Trigger(revised, noTarget))
        assertEquals(listOf(revised, noTarget), restarts)
    }
}
