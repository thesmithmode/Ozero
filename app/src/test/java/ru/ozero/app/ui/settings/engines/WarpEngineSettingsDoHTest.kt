package ru.ozero.app.ui.settings.engines

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginewarp.DoHProvider
import ru.ozero.enginewarp.WarpConfig
import kotlin.test.assertEquals
import kotlin.test.assertNull

@OptIn(ExperimentalCoroutinesApi::class)
class WarpEngineSettingsDoHTest : WarpEngineSettingsTestFixtures() {

    @Test
    fun `onStartEdit открывает draft с doHProvider из слота`() = runTest {
        val id = store.addSlot("S", sampleConfig.copy(doHProvider = DoHProvider.GOOGLE_8888))
        advanceUntilIdle()
        vm.onStartEdit(id)
        assertEquals(DoHProvider.GOOGLE_8888, vm.uiState.value.editDraft?.doHProvider)
    }

    @Test
    fun `onSetDoHProvider обновляет doHProvider в draft`() = runTest {
        val id = store.addSlot("S", sampleConfig)
        advanceUntilIdle()
        vm.onStartEdit(id)
        vm.onSetDoHProvider(DoHProvider.CLOUDFLARE_1111)
        assertEquals(DoHProvider.CLOUDFLARE_1111, vm.uiState.value.editDraft?.doHProvider)
    }

    @Test
    fun `onSetDoHProvider без открытого draft — ничего не меняет`() = runTest {
        advanceUntilIdle()
        vm.onSetDoHProvider(DoHProvider.CLOUDFLARE_1111)
        assertNull(vm.uiState.value.editDraft)
    }

    @Test
    fun `onSaveEdit сохраняет doHProvider в WarpConfig`() = runTest {
        val id = store.addSlot("S", sampleConfig)
        advanceUntilIdle()
        vm.onStartEdit(id)
        vm.onSetDoHProvider(DoHProvider.ADGUARD)
        vm.onSaveEdit()
        advanceUntilIdle()
        assertEquals(DoHProvider.ADGUARD, store.lastUpdateCall?.third?.doHProvider)
    }

    @Test
    fun `selectedDoHProvider отражает doHProvider из draft`() = runTest {
        val id = store.addSlot("S", sampleConfig.copy(doHProvider = DoHProvider.GOOGLE_8844))
        advanceUntilIdle()
        vm.onStartEdit(id)
        advanceUntilIdle()
        assertEquals(DoHProvider.GOOGLE_8844, vm.selectedDoHProvider.value)
    }

    @Test
    fun `selectedDoHProvider без draft использует Cloudflare DoH default как PORTAL WG`() = runTest {
        advanceUntilIdle()

        assertEquals(WarpConfig.DEFAULT_DOH_PROVIDER, vm.selectedDoHProvider.value)
    }
}
