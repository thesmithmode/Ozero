package ru.ozero.app.vpn

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.commonvpn.TunnelState
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.settings.GfVpnOptions
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AutomaticFallbackRestartTest : EngineSettingsRestartObserverTestBase() {
    @Test
    fun unrelatedSettingsDoNotInterruptAnAutomaticFallback() = runTest(dispatcher) {
        val state = MutableStateFlow<TunnelState>(TunnelState.Connected(EngineId.URNETWORK, 1080))
        val requested = mutableListOf<EngineSettingsRestartObserver.Snapshot>()
        val observer = newObserver(state) { requested.add(it) }
        val initial = snapshot(null, engineAutoPriority = listOf(EngineId.GFVPN, EngineId.URNETWORK))
        val other = initial.copy(operaRegion = "AS")
        observer.handle(trigger(initial, other))
        assertTrue(requested.isEmpty())
        val updated = other.copy(ipv6Enabled = true)
        observer.handle(trigger(other, updated))
        state.value = TunnelState.Disconnecting
        observer.handle(trigger(updated, initial))
        state.value = TunnelState.Connected(EngineId.GFVPN, 1081)
        val options = initial.copy(gfVpnOptions = GfVpnOptions(transport = "H2"))
        observer.handle(trigger(initial, options))
        val reordered = options.copy(engineAutoPriority = listOf(EngineId.URNETWORK, EngineId.GFVPN))
        observer.handle(trigger(options, reordered))
        assertEquals(listOf(updated, options, reordered), requested)
    }

    @Test
    fun enteringAutoOrLosingEligibilityReevaluatesConnectedEngine() = runTest(dispatcher) {
        val state = MutableStateFlow<TunnelState>(TunnelState.Connected(EngineId.URNETWORK, 1080))
        val requested = mutableListOf<EngineSettingsRestartObserver.Snapshot>()
        val observer = newObserver(state) { requested.add(it) }
        val manual = snapshot(EngineId.URNETWORK)
        val auto = snapshot(null, engineAutoPriority = listOf(EngineId.WARP, EngineId.URNETWORK))
        observer.handle(trigger(manual, auto))
        val removed = auto.copy(engineAutoPriority = listOf(EngineId.WARP))
        observer.handle(trigger(auto, removed))
        val changed = removed.copy(operaRegion = "AS")
        observer.handle(trigger(removed, changed))
        assertEquals(listOf(auto, removed, changed), requested)
    }
}
