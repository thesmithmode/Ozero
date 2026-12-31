package ru.ozero.app

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.preferencesOf
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.app.settings.SettingsRepositoryImpl
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.settings.AutoStartGateway
import ru.ozero.enginescore.settings.SettingsKeys
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.TrafficMode
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class MainViewModelSettingsTest : MainViewModelFixture() {
    @Test
    fun trafficModeMirrorsSettingsRepository() = runTest {
        settingsRepository.emit(SettingsModel.DEFAULT.copy(trafficMode = TrafficMode.PROXY))
        advanceUntilIdle()
        assertEquals(TrafficMode.PROXY, viewModel.trafficMode.value)
    }

    @Test
    fun engineAutoPriorityMirrorsSettingsRepository() = runTest {
        val priority = listOf(EngineId.WARP, EngineId.URNETWORK, EngineId.BYEDPI)
        settingsRepository.emit(SettingsModel.DEFAULT.copy(engineAutoPriority = priority))
        advanceUntilIdle()
        assertEquals(priority, viewModel.engineAutoPriority.value)
    }

    @Test
    fun manualEngineDefaultIsNull() {
        assertNull(viewModel.manualEngine.value)
    }

    @Test
    fun manualEngineMirrorsSettingsRepository() = runTest {
        settingsRepository.emit(SettingsModel.DEFAULT.copy(manualEngine = EngineId.BYEDPI))
        advanceUntilIdle()
        assertEquals(EngineId.BYEDPI, viewModel.manualEngine.value)
    }

    @Test
    fun onManualEngineSelectForwardsToRepository() = runTest {
        viewModel.onManualEngineSelect(EngineId.BYEDPI)
        advanceUntilIdle()
        assertEquals(listOf<EngineId?>(EngineId.BYEDPI), settingsRepository.manualEngineUpdates)
    }

    @Test
    fun onManualEngineSelectMarksSwitchingDuringConnecting() = runTest {
        tunnelController.onProbing(EngineId.URNETWORK)
        tunnelController.onConnecting(EngineId.URNETWORK)
        advanceUntilIdle()

        viewModel.onManualEngineSelect(EngineId.WARP)
        advanceUntilIdle()

        val sw = tunnelController.switching.value
        assertEquals(
            EngineId.URNETWORK,
            sw?.from,
            "tap chip WARP во время Connecting=URnetwork → switching from URnetwork. " +
                "Регрессия 2026-05-20: chip переключался мгновенно, switching marker ставился только при " +
                "Connected, поэтому при race (chip change во время Connecting) UI показывал chip=WARP " +
                "но engine=URnetwork без жёлтой кнопки.",
        )
        assertEquals(EngineId.WARP, sw?.to, "switching.to=WARP — целевой engine")
    }

    @Test
    fun onManualEngineSelectMarksSwitchingDuringProbing() = runTest {
        tunnelController.onProbing(EngineId.URNETWORK)
        advanceUntilIdle()

        viewModel.onManualEngineSelect(EngineId.WARP)
        advanceUntilIdle()

        val sw = tunnelController.switching.value
        assertEquals(EngineId.URNETWORK, sw?.from)
        assertEquals(EngineId.WARP, sw?.to)
    }

    @Test
    fun onManualEngineSelectNoSwitchingWhenIdle() = runTest {
        viewModel.onManualEngineSelect(EngineId.WARP)
        advanceUntilIdle()
        assertNull(
            tunnelController.switching.value,
            "Idle → switching marker не должен ставиться: нечего переключать",
        )
    }

    @Test
    fun onManualEngineSelectSameEngineDoesNotStartSwitching() = runTest {
        tunnelController.onProbing(EngineId.WARP)
        tunnelController.onConnecting(EngineId.WARP)
        advanceUntilIdle()

        viewModel.onManualEngineSelect(EngineId.WARP)
        advanceUntilIdle()

        assertNull(tunnelController.switching.value)
        assertEquals(listOf<EngineId?>(EngineId.WARP), settingsRepository.manualEngineUpdates)
    }

    @Test
    fun failedManualSelectionDoesNotAdvertiseSwitchingUntilPreferencesReallyCommit() = runTest {
        val store = ManualSelectionStore()
        val release = CompletableDeferred<Unit>()
        store.beforeCommit = {
            release.await()
            throw IOException("temporarily read-only settings")
        }
        val vm = newViewModel(repository = actualRepository(store))
        try {
            tunnelController.onProbing(EngineId.WARP)
            tunnelController.onConnecting(EngineId.WARP)
            runCurrent()
            vm.onManualEngineSelect(EngineId.BYEDPI)
            runCurrent()
            assertNull(tunnelController.switching.value)
            assertEquals(EngineId.WARP.name, store.data.value[SettingsKeys.MANUAL_ENGINE])
            release.complete(Unit)
            runCurrent()
            assertNull(tunnelController.switching.value)
            assertEquals(EngineId.WARP, vm.manualEngine.value)
            store.beforeCommit = {}
            vm.onManualEngineSelect(EngineId.BYEDPI)
            runCurrent()
            assertEquals(EngineId.BYEDPI.name, store.data.value[SettingsKeys.MANUAL_ENGINE])
            assertEquals(EngineId.BYEDPI, vm.manualEngine.value)
            assertEquals(EngineId.BYEDPI, tunnelController.switching.value?.to)
        } finally {
            vm.viewModelScope.cancel()
            runCurrent()
        }
    }

    @Test
    fun aSupersededSelectionCannotPublishAFalseTransitionWhileItsWriteIsHeld() = runTest {
        val store = ManualSelectionStore()
        val entered = CompletableDeferred<Unit>()
        store.beforeCommit = { next ->
            if (next[SettingsKeys.MANUAL_ENGINE] == EngineId.BYEDPI.name) {
                entered.complete(Unit)
                awaitCancellation()
            }
        }
        val vm = newViewModel(repository = actualRepository(store))
        try {
            tunnelController.onProbing(EngineId.WARP)
            tunnelController.onConnecting(EngineId.WARP)
            runCurrent()
            vm.onManualEngineSelect(EngineId.BYEDPI)
            runCurrent()
            assertTrue(entered.isCompleted)
            assertNull(tunnelController.switching.value)
            vm.onManualEngineSelect(EngineId.FPTN)
            runCurrent()
            assertEquals(EngineId.FPTN.name, store.data.value[SettingsKeys.MANUAL_ENGINE])
            assertEquals(EngineId.FPTN, vm.manualEngine.value)
            assertEquals(EngineId.FPTN, tunnelController.switching.value?.to)
        } finally {
            vm.viewModelScope.cancel()
            runCurrent()
        }
    }

    @Test
    fun committedWarpChoiceUsesStoredTransportWithoutReplacingAnActiveTransition() = runTest {
        val store = ManualSelectionStore()
        store.data.value = preferencesOf(
            SettingsKeys.MANUAL_ENGINE to EngineId.BYEDPI.name,
            SettingsKeys.WARP_TRANSPORT to EngineId.MASQUE.name,
        )
        val vm = newViewModel(repository = actualRepository(store))
        try {
            tunnelController.onProbing(EngineId.BYEDPI)
            tunnelController.onConnecting(EngineId.BYEDPI)
            tunnelController.onSwitchingStarted(from = EngineId.BYEDPI, to = EngineId.URNETWORK)
            val existing = tunnelController.switching.value
            runCurrent()
            vm.onManualEngineSelect(EngineId.WARP)
            runCurrent()
            assertEquals(EngineId.MASQUE.name, store.data.value[SettingsKeys.MANUAL_ENGINE])
            assertSame(existing, tunnelController.switching.value)
        } finally {
            vm.viewModelScope.cancel()
            runCurrent()
        }
    }

    @Test
    fun choosingTheUnchangedStoredEngineDoesNotInventARestartOfTheActiveEngine() = runTest {
        val store = ManualSelectionStore()
        var writes = 0
        store.beforeCommit = { writes++ }
        val vm = newViewModel(repository = actualRepository(store))
        try {
            tunnelController.onProbing(EngineId.BYEDPI)
            tunnelController.onConnecting(EngineId.BYEDPI)
            runCurrent()
            vm.onManualEngineSelect(EngineId.WARP)
            runCurrent()
            assertEquals(EngineId.WARP, vm.manualEngine.value)
            assertEquals(0, writes)
            assertNull(tunnelController.switching.value)
        } finally {
            vm.viewModelScope.cancel()
            runCurrent()
        }
    }

    @Test
    fun rapidCommittedChoicesUpdateThePendingHomeHintAndRevertingClearsItBeforeRestart() = runTest {
        val store = ManualSelectionStore()
        val vm = newViewModel(repository = actualRepository(store))
        try {
            tunnelController.onProbing(EngineId.WARP)
            tunnelController.onConnecting(EngineId.WARP)
            runCurrent()
            vm.onManualEngineSelect(EngineId.BYEDPI)
            runCurrent()
            assertEquals(EngineId.BYEDPI, tunnelController.switching.value?.to)
            vm.onManualEngineSelect(EngineId.FPTN)
            runCurrent()
            assertEquals(EngineId.FPTN.name, store.data.value[SettingsKeys.MANUAL_ENGINE])
            assertEquals(EngineId.FPTN, tunnelController.switching.value?.to)
            vm.onManualEngineSelect(EngineId.WARP)
            runCurrent()
            assertEquals(EngineId.WARP.name, store.data.value[SettingsKeys.MANUAL_ENGINE])
            assertNull(tunnelController.switching.value)
        } finally {
            vm.viewModelScope.cancel()
            runCurrent()
        }
    }

    private fun actualRepository(store: ManualSelectionStore) = SettingsRepositoryImpl(
        store,
        object : AutoStartGateway {
            override fun setAutoStart(enabled: Boolean) = Unit
        },
    )

    private class ManualSelectionStore : DataStore<Preferences> {
        override val data = MutableStateFlow(preferencesOf(SettingsKeys.MANUAL_ENGINE to EngineId.WARP.name))
        var beforeCommit: suspend (Preferences) -> Unit = {}

        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
            val next = transform(data.value)
            beforeCommit(next)
            data.value = next
            return next
        }
    }
}
