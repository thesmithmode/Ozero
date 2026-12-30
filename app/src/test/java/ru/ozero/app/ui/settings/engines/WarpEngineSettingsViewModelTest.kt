package ru.ozero.app.ui.settings.engines

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class WarpEngineSettingsViewModelTest : WarpEngineSettingsTestFixtures() {

    @Test
    fun `init подхватывает слоты из store`() = runTest {
        store.addSlot("Test", sampleConfig)
        val freshVm = WarpEngineSettingsViewModel(store, FakeAutoConfig(), FakeFileImporter())
        advanceUntilIdle()
        assertEquals(1, freshVm.uiState.value.slots.size)
        assertEquals("Test", freshVm.uiState.value.slots[0].name)
    }

    @Test
    fun `init с пустым store — НЕ запускает register без действия пользователя`() = runTest {
        auto.setConfig(sampleConfig)
        advanceUntilIdle()
        assertEquals(0, auto.callCount, "Пустой store не должен запускать register без клика")
        assertTrue(vm.uiState.value.slots.isEmpty())
    }

    @Test
    fun `init с непустым store — НЕ запускает register`() = runTest {
        store.addSlot("Existing", sampleConfig)
        val freshAuto = FakeAutoConfig()
        val freshVm = WarpEngineSettingsViewModel(store, freshAuto, FakeFileImporter())
        advanceUntilIdle()
        assertEquals(0, freshAuto.callCount, "Непустой store не должен запускать register")
        assertEquals(1, freshVm.uiState.value.slots.size)
    }

    @Test
    fun `migration fail — register НЕ запускается`() = runTest {
        val throwingStore = object : FakeWarpStore() {
            override suspend fun migrateIfNeeded() = error("migration boom")
        }
        val freshAuto = FakeAutoConfig()
        val freshVm = WarpEngineSettingsViewModel(
            throwingStore, freshAuto, FakeFileImporter(),
        )
        advanceUntilIdle()
        assertEquals(0, freshAuto.callCount, "Migration fail не должен запускать register")
        assertEquals("migration boom", freshVm.uiState.value.errorMessage)
    }

    @Test
    fun `activeSlotId обновляется когда слот становится активным`() = runTest {
        val id = store.addSlot("Slot1", sampleConfig)
        advanceUntilIdle()
        assertEquals(id, vm.uiState.value.activeSlotId)
    }

    @Test
    fun `slots обновляется в реальном времени через store`() = runTest {
        advanceUntilIdle()
        assertEquals(0, vm.uiState.value.slots.size)
        store.addSlot("A", sampleConfig)
        advanceUntilIdle()
        assertEquals(1, vm.uiState.value.slots.size)
    }

    @Test
    fun `onSetActive делегирует в store`() = runTest {
        val id1 = store.addSlot("A", sampleConfig)
        val id2 = store.addSlot("B", sampleConfig.copy(privateKey = "p2"))
        advanceUntilIdle()
        assertEquals(id1, vm.uiState.value.activeSlotId)
        vm.onSetActive(id2)
        advanceUntilIdle()
        assertEquals(id2, vm.uiState.value.activeSlotId)
        assertEquals(id2, store.setActiveCalls.lastOrNull())
    }

    @Test
    fun `onDeleteSlot делегирует в store`() = runTest {
        val id = store.addSlot("A", sampleConfig)
        advanceUntilIdle()
        vm.onDeleteSlot(id)
        advanceUntilIdle()
        assertEquals(0, store.slotCount())
    }

    @Test
    fun `init — ошибка миграции — errorMessage установлен`() = runTest {
        val throwingStore = object : FakeWarpStore() {
            override suspend fun migrateIfNeeded() = error("migration boom")
        }
        val vm = WarpEngineSettingsViewModel(
            throwingStore, FakeAutoConfig(), FakeFileImporter(),
        )
        advanceUntilIdle()
        assertEquals("migration boom", vm.uiState.value.errorMessage)
    }
}
