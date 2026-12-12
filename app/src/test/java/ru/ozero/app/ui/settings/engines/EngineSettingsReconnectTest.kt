package ru.ozero.app.ui.settings.engines

import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import ru.ozero.app.urnetwork.UrnetworkBalanceRepository
import ru.ozero.app.urnetwork.UrnetworkBalanceState
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.settings.GfVpnOptions
import ru.ozero.enginescore.settings.SettingsRepository
import ru.ozero.engineurnetwork.UrnetworkConfigStore
import ru.ozero.engineurnetwork.UrnetworkSdkBridge
import ru.ozero.engineurnetwork.UrnetworkWindowType
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class EngineSettingsReconnectTest {
    private val dispatcher = StandardTestDispatcher()
    private val tunnel = activeTunnel()
    private val store = fakeUrnetworkConfigStore()
    private val balance = object : UrnetworkBalanceRepository {
        override val state = MutableStateFlow(UrnetworkBalanceState.INITIAL)
        override suspend fun refresh() = Unit
    }

    @BeforeEach
    fun setup() = Dispatchers.setMain(dispatcher)

    @AfterEach
    fun cleanup() = Dispatchers.resetMain()

    @Test
    fun rapidChangesApplyTheWholeCommittedProfile() = runTest(dispatcher) {
        val bridge = FakeUrnetworkBridge()
        val vm = UrnetworkEngineSettingsViewModel(bridge, store, tunnel, balance)
        try {
            runCurrent()
            vm.selectWindowType(UrnetworkWindowType.SPEED)
            vm.toggleFixedIpSize(true)
            vm.toggleAllowDirect(false)
            runCurrent()
            val committed = store.config().first()
            assertEquals(UrnetworkWindowType.SPEED, committed.windowType)
            assertTrue(committed.fixedIpSize)
            assertFalse(committed.allowDirect)
            assertEquals(committed.windowType, bridge.lastAppliedWindowType)
            assertEquals(committed.fixedIpSize, bridge.lastAppliedFixedIp)
            assertEquals(committed.allowDirect, bridge.lastAppliedAllowDirect)
        } finally {
            vm.viewModelScope.cancel()
        }
    }

    @Test
    fun stopBeforeDispatchPersistsForNextConnectionWithoutTouchingOldBridge() = runTest(dispatcher) {
        val bridge = FakeUrnetworkBridge()
        val vm = UrnetworkEngineSettingsViewModel(bridge, store, tunnel, balance)
        try {
            runCurrent()
            vm.toggleFixedIpSize(true)
            tunnel.onDisconnecting()
            runCurrent()
            assertTrue(store.config().first().fixedIpSize)
            assertEquals(null, bridge.lastAppliedFixedIp)
            tunnel.reset()
            tunnel.onProbing(EngineId.URNETWORK)
            tunnel.onConnecting(EngineId.URNETWORK)
            runCurrent()
            vm.toggleAllowDirect(false)
            runCurrent()
            assertEquals(true, bridge.lastAppliedFixedIp)
            assertEquals(false, bridge.lastAppliedAllowDirect)
        } finally {
            vm.viewModelScope.cancel()
        }
    }

    @Test
    fun trafficPollingKeepsLastSampleOnFailureAndStartsFreshAfterReconnect() = runTest(dispatcher) {
        var polls = 0
        val bridge = object : UrnetworkSdkBridge by FakeUrnetworkBridge() {
            override fun unpaidByteCount(): Long = when (++polls) {
                1 -> 123
                2 -> error("unavailable")
                else -> 5
            }
        }
        val vm = UrnetworkEngineSettingsViewModel(bridge, store, tunnel, balance)
        try {
            backgroundScope.launch { vm.sharedTrafficBytes.collect {} }
            runCurrent()
            assertEquals(123L, vm.sharedTrafficBytes.value)
            advanceTimeBy(10_000)
            runCurrent()
            assertEquals(2, polls)
            assertEquals(123L, vm.sharedTrafficBytes.value)
            tunnel.onDisconnecting()
            runCurrent()
            advanceTimeBy(30_000)
            assertEquals(0L, vm.sharedTrafficBytes.value)
            assertEquals(2, polls)
            tunnel.reset()
            tunnel.onProbing(EngineId.URNETWORK)
            tunnel.onConnecting(EngineId.URNETWORK)
            runCurrent()
            assertEquals(5L, vm.sharedTrafficBytes.value)
        } finally {
            vm.viewModelScope.cancel()
        }
    }

    @Test
    fun queuedGfEditCannotChangeOptionsDuringStartupAndCanBeRetriedAfterStop() = runTest(dispatcher) {
        val gate = CompletableDeferred<Unit>()
        val target = FakeSettingsRepo()
        val repository = object : SettingsRepository by target {
            override suspend fun updateGfVpnOptions(transform: (GfVpnOptions) -> GfVpnOptions) {
                gate.await()
                target.updateGfVpnOptions(transform)
            }
        }
        val controller = idleTunnel()
        val vm = GfVpnSettingsViewModel(repository, controller)
        try {
            runCurrent()
            val initial = vm.settings.value.gfVpnOptions
            val update = initial.copy(autoUpdate = !initial.autoUpdate)
            vm.updateOptions { update }
            runCurrent()
            controller.onProbing(EngineId.GFVPN)
            controller.onConnecting(EngineId.GFVPN)
            gate.complete(Unit)
            runCurrent()
            assertFalse(vm.editable.value)
            assertEquals(initial, vm.settings.value.gfVpnOptions)
            controller.onDisconnecting()
            controller.reset()
            runCurrent()
            assertTrue(vm.editable.value)
            vm.updateOptions { update }
            runCurrent()
            assertEquals(update, vm.settings.value.gfVpnOptions)
        } finally {
            vm.viewModelScope.cancel()
        }
    }

    @Test
    fun engineSwitchDuringProfileReadDoesNotApplyToTheNewTunnel() = runTest(dispatcher) {
        val gate = CompletableDeferred<Unit>()
        var delayRead = false
        val slowStore = object : UrnetworkConfigStore by store {
            override fun config() = store.config().onStart { if (delayRead) gate.await() }
        }
        val bridge = FakeUrnetworkBridge()
        val vm = UrnetworkEngineSettingsViewModel(bridge, slowStore, tunnel, balance)
        try {
            runCurrent()
            delayRead = true
            vm.toggleFixedIpSize(true)
            runCurrent()
            assertTrue(store.config().first().fixedIpSize)
            tunnel.onDisconnecting()
            tunnel.reset()
            tunnel.onProbing(EngineId.GFVPN)
            tunnel.onConnecting(EngineId.GFVPN)
            runCurrent()
            assertFalse(vm.isUrnetworkActive.value)
            tunnel.onEngineStarted(EngineId.GFVPN, 1082)
            gate.complete(Unit)
            runCurrent()
            assertFalse(vm.isUrnetworkActive.value)
            assertEquals(null, bridge.lastAppliedFixedIp)
        } finally {
            vm.viewModelScope.cancel()
        }
    }
}
