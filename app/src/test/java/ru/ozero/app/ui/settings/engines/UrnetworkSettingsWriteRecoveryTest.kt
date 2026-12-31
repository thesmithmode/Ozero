package ru.ozero.app.ui.settings.engines

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.app.urnetwork.UrnetworkBalanceRepository
import ru.ozero.app.urnetwork.UrnetworkBalanceState
import ru.ozero.engineurnetwork.DataStoreUrnetworkConfigStore
import ru.ozero.engineurnetwork.UrnetworkConfig
import ru.ozero.engineurnetwork.UrnetworkProvideNetworkMode
import ru.ozero.engineurnetwork.UrnetworkWindowType
import java.io.File
import java.io.IOException
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class UrnetworkSettingsWriteRecoveryTest {
    @TempDir lateinit var temp: File

    @Test
    fun rejectedNetworkChoicePreservesCommittedModeUntilRealRetry() = withPreferences { fixture ->
        val initial = fixture.store.config().first()
        val before = fixture.file.readBytes()
        fixture.gate.refuse = true
        fixture.vm.selectProvideNetworkMode(UrnetworkProvideNetworkMode.ALL)
        advanceUntilIdle()

        assertEquals(1, fixture.gate.refusals)
        assertTrue(fixture.vm.saveFailed.value)
        assertEquals(initial, fixture.store.config().first())
        assertContentEquals(before, fixture.file.readBytes())
        assertEquals(UrnetworkProvideNetworkMode.WIFI, fixture.vm.provideNetworkMode.value)
        assertNull(fixture.bridge.lastProvideNetworkMode)

        fixture.vm.selectWindowType(UrnetworkWindowType.QUALITY)
        advanceUntilIdle()
        assertTrue(fixture.vm.saveFailed.value)

        fixture.vm.selectProvideNetworkMode(UrnetworkProvideNetworkMode.ALL)
        advanceUntilIdle()
        assertFalse(fixture.vm.saveFailed.value)
        assertEquals(UrnetworkProvideNetworkMode.ALL, fixture.store.config().first().provideNetworkMode)
        assertEquals(UrnetworkProvideNetworkMode.ALL, fixture.vm.provideNetworkMode.value)
        assertEquals(UrnetworkProvideNetworkMode.ALL, fixture.bridge.lastProvideNetworkMode)
        fixture.reopenAndAssert(
            initial.copy(
                provideNetworkMode = UrnetworkProvideNetworkMode.ALL, windowType = UrnetworkWindowType.QUALITY,
            ),
        )
    }

    @Test
    fun rejectedPerformanceChoicesDoNotApplyAndCanBeRetried() = withPreferences { fixture ->
        val initial = fixture.store.config().first()
        val before = fixture.file.readBytes()

        fixture.gate.refuse = true
        fixture.vm.selectWindowType(UrnetworkWindowType.SPEED)
        advanceUntilIdle()
        fixture.gate.refuse = true
        fixture.vm.toggleFixedIpSize(true)
        advanceUntilIdle()
        fixture.gate.refuse = true
        fixture.vm.toggleAllowDirect(false)
        advanceUntilIdle()

        assertEquals(3, fixture.gate.refusals)
        assertTrue(fixture.vm.saveFailed.value)
        assertEquals(initial, fixture.store.config().first())
        assertContentEquals(before, fixture.file.readBytes())
        assertEquals(UrnetworkWindowType.AUTO, fixture.vm.windowType.value)
        assertEquals(false, fixture.vm.fixedIpSize.value)
        assertEquals(true, fixture.vm.allowDirect.value)
        assertNull(fixture.bridge.lastAppliedWindowType)
        assertNull(fixture.bridge.lastAppliedFixedIp)
        assertNull(fixture.bridge.lastAppliedAllowDirect)

        fixture.vm.selectWindowType(UrnetworkWindowType.SPEED)
        advanceUntilIdle()
        assertTrue(fixture.vm.saveFailed.value)
        fixture.vm.toggleFixedIpSize(true)
        advanceUntilIdle()
        assertTrue(fixture.vm.saveFailed.value)
        fixture.vm.toggleAllowDirect(false)
        advanceUntilIdle()
        assertFalse(fixture.vm.saveFailed.value)
        val updated = initial.copy(windowType = UrnetworkWindowType.SPEED, fixedIpSize = true, allowDirect = false)
        assertEquals(updated, fixture.store.config().first())
        assertEquals(UrnetworkWindowType.SPEED, fixture.vm.windowType.value)
        assertEquals(true, fixture.vm.fixedIpSize.value)
        assertEquals(false, fixture.vm.allowDirect.value)
        assertEquals(UrnetworkWindowType.SPEED, fixture.bridge.lastAppliedWindowType)
        assertEquals(true, fixture.bridge.lastAppliedFixedIp)
        assertEquals(false, fixture.bridge.lastAppliedAllowDirect)
        fixture.reopenAndAssert(updated)
    }

    @Test
    fun cancellingTheScreenDuringAWriteDoesNotReportFailureOrApplyTheChoice() = withPreferences { fixture ->
        val initial = fixture.store.config().first()
        val before = fixture.file.readBytes()
        val entered = CompletableDeferred<Unit>()
        fixture.gate.beforeMutation = {
            entered.complete(Unit)
            awaitCancellation()
        }
        fixture.vm.selectProvideNetworkMode(UrnetworkProvideNetworkMode.ALL)
        runCurrent()
        assertTrue(entered.isCompleted)
        requireNotNull(fixture.vm.viewModelScope.coroutineContext[Job]).cancelAndJoin()
        runCurrent()
        fixture.gate.beforeMutation = {}
        assertFalse(fixture.vm.saveFailed.value)
        assertEquals(initial, fixture.store.config().first())
        assertContentEquals(before, fixture.file.readBytes())
        assertNull(fixture.bridge.lastProvideNetworkMode)
    }

    private fun withPreferences(block: suspend TestScope.(Fixture) -> Unit) = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val file = File(temp, "urnetwork.preferences_pb")
        val gate = FailureGate(PreferenceDataStoreFactory.create(scope = scope) { file })
        val store = DataStoreUrnetworkConfigStore(gate)
        val bridge = FakeUrnetworkBridge()
        val balance = object : UrnetworkBalanceRepository {
            override val state = MutableStateFlow(UrnetworkBalanceState.INITIAL)
            override suspend fun refresh() = Unit
        }
        var vm: UrnetworkEngineSettingsViewModel? = null
        try {
            store.update { it }
            val model = UrnetworkEngineSettingsViewModel(bridge, store, activeTunnel(), balance)
            vm = model
            advanceUntilIdle()
            block(Fixture(file, scope, gate, store, bridge, model))
        } finally {
            vm?.viewModelScope?.cancel()
            scope.cancel()
            runCurrent()
            Dispatchers.resetMain()
        }
    }

    private class Fixture(
        val file: File,
        val scope: CoroutineScope,
        val gate: FailureGate,
        val store: DataStoreUrnetworkConfigStore,
        val bridge: FakeUrnetworkBridge,
        val vm: UrnetworkEngineSettingsViewModel,
    ) {
        suspend fun reopenAndAssert(expected: UrnetworkConfig) {
            requireNotNull(vm.viewModelScope.coroutineContext[Job]).cancelAndJoin()
            requireNotNull(scope.coroutineContext[Job]).cancelAndJoin()
            val next = CoroutineScope(SupervisorJob() + Dispatchers.Main)
            try {
                val loaded = DataStoreUrnetworkConfigStore(PreferenceDataStoreFactory.create(scope = next) { file })
                assertEquals(expected, loaded.config().first())
            } finally {
                requireNotNull(next.coroutineContext[Job]).cancelAndJoin()
            }
        }
    }

    private class FailureGate(private val delegate: DataStore<Preferences>) : DataStore<Preferences> by delegate {
        var beforeMutation: suspend () -> Unit = {}
        var refuse = false
        var refusals = 0

        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
            delegate.updateData { current ->
                val next = transform(current)
                if (next != current) beforeMutation()
                if (refuse && next != current) {
                    refuse = false
                    refusals++
                    throw IOException("local write refused")
                }
                next
            }
    }
}
