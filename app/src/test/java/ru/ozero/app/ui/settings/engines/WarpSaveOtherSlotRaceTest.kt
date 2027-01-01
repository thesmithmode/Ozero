package ru.ozero.app.ui.settings.engines

import androidx.lifecycle.viewModelScope
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import ru.ozero.app.R
import ru.ozero.enginewarp.WarpAutoConfig
import ru.ozero.enginewarp.WarpConfig
import ru.ozero.enginewarp.WarpConfigSlot
import ru.ozero.enginewarp.WarpConfigSlotStore
import ru.ozero.enginewarp.WarpFileImporter
import ru.ozero.enginewarp.WarpSlotMissingException
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

@OptIn(ExperimentalCoroutinesApi::class)
class WarpSaveOtherSlotRaceTest {
    private val dispatcher = StandardTestDispatcher()
    private val config = WarpConfig(
        privateKey = "private", publicKey = "public", peerPublicKey = "peer",
        peerEndpoint = "192.0.2.1:443", interfaceAddressV4 = "192.0.2.4", interfaceAddressV6 = "2001:db8::4/128",
    )
    private val first = WarpConfigSlot(id = "first", name = "First", config = config, isActive = true)
    private val second = first.copy(id = "second", name = "Second", isActive = false)
    private val slots = MutableStateFlow(listOf(first, second))
    private val store = mockk<WarpConfigSlotStore>(relaxUnitFun = true)
    private lateinit var model: WarpEngineSettingsViewModel

    @BeforeEach
    fun setup() {
        Dispatchers.setMain(dispatcher)
        every { store.slots() } returns slots
        coEvery { store.migrateIfNeeded() } returns Unit
        model = WarpEngineSettingsViewModel(store, mockk<WarpAutoConfig>(), mockk<WarpFileImporter>())
    }

    @AfterEach
    fun cleanup() {
        model.viewModelScope.cancel()
        Dispatchers.resetMain()
    }

    @Test
    fun missingFirstSlotDoesNotPreventEditingAndSavingSecond() = runTest(dispatcher) {
        coEvery { store.updateSlot(first.id, any(), any(), any(), any()) } throws WarpSlotMissingException()
        coEvery { store.updateSlot(second.id, any(), any(), any(), any()) } returns Unit
        advanceUntilIdle()
        model.onStartEdit(first.id)
        slots.value = listOf(second)
        runCurrent()
        model.onSaveEdit()
        runCurrent()
        assertEquals(first.id, assertNotNull(model.uiState.value.editDraft).slotId)
        assertEquals(R.string.error_generic, model.uiState.value.errorMessageRes)

        model.onStartEdit(second.id)
        model.onSaveEdit()
        runCurrent()
        assertNull(model.uiState.value.editDraft)
        assertNull(model.uiState.value.errorMessageRes)
        coVerify(exactly = 1) { store.updateSlot(second.id, second.name, any(), any(), any()) }
    }

    @Test
    fun lateFirstSaveCompletionDoesNotCloseOrSaveSecondDraft() = runTest(dispatcher) {
        val finish = CompletableDeferred<Unit>()
        coEvery { store.updateSlot(first.id, any(), any(), any(), any()) } coAnswers { finish.await() }
        coEvery { store.updateSlot(second.id, any(), any(), any(), any()) } returns Unit
        advanceUntilIdle()
        model.onStartEdit(first.id)
        model.onSaveEdit()
        runCurrent()
        slots.value = listOf(second)
        runCurrent()
        model.onStartEdit(second.id)
        val secondDraft = assertNotNull(model.uiState.value.editDraft)
        finish.complete(Unit)
        runCurrent()
        assertEquals(secondDraft, model.uiState.value.editDraft)
        coVerify(exactly = 0) { store.updateSlot(second.id, any(), any(), any(), any()) }

        model.onSaveEdit()
        runCurrent()
        assertNull(model.uiState.value.editDraft)
        coVerify(exactly = 1) { store.updateSlot(second.id, second.name, any(), any(), any()) }
    }
}
