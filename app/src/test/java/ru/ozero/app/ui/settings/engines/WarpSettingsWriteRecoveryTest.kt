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
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import ru.ozero.app.R
import ru.ozero.enginewarp.ImportedWarpConfig
import ru.ozero.enginewarp.RegisteredWarpConfig
import ru.ozero.enginewarp.WarpAutoConfig
import ru.ozero.enginewarp.WarpConfig
import ru.ozero.enginewarp.WarpConfigSlot
import ru.ozero.enginewarp.WarpConfigSlotStore
import ru.ozero.enginewarp.WarpFileImporter
import ru.ozero.enginewarp.WarpSlotMissingException
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.ProviderException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class WarpSettingsWriteRecoveryTest {
    private val dispatcher = StandardTestDispatcher()
    private val config = WarpConfig(
        privateKey = "private",
        publicKey = "public",
        peerPublicKey = "peer",
        peerEndpoint = "192.0.2.1:443",
        interfaceAddressV4 = "192.0.2.4",
        interfaceAddressV6 = "2001:db8::4/128",
        accountLicense = "old license",
    )
    private val existing = WarpConfigSlot(
        id = "initial",
        name = "first",
        config = config,
        isActive = true,
        endpointList = listOf(config.peerEndpoint, "192.0.2.2:443"),
    )
    private val slots = MutableStateFlow(listOf(existing))
    private val store = mockk<WarpConfigSlotStore>(relaxUnitFun = true)
    private val registration = mockk<WarpAutoConfig>()
    private val importer = mockk<WarpFileImporter>()
    private lateinit var model: WarpEngineSettingsViewModel
    private val state get() = model.uiState.value

    @BeforeEach
    fun setup() {
        Dispatchers.setMain(dispatcher)
        every { store.slots() } returns slots
        coEvery { store.migrateIfNeeded() } throws IOException()
        model = WarpEngineSettingsViewModel(store, registration, importer)
    }

    @AfterEach
    fun cleanup() {
        model.viewModelScope.cancel()
        Dispatchers.resetMain()
    }

    @Test
    fun delayedDeleteSuccessDoesNotClearTheLaterFailedDeletion() = runTest(dispatcher) {
        val other = existing.copy(id = "other", isActive = false)
        slots.value = listOf(existing, other)
        val releaseFirst = CompletableDeferred<Unit>()
        coEvery { store.delete(other.id) } coAnswers {
            releaseFirst.await()
            slots.value = listOf(existing)
        }
        coEvery { store.delete(existing.id) } throws IOException("refused")
        model.onDeleteSlot(other.id)
        runCurrent()
        model.onDeleteSlot(existing.id)
        runCurrent()
        assertEquals(R.string.error_generic, state.errorMessageRes)
        releaseFirst.complete(Unit)
        runCurrent()
        assertEquals(listOf(existing), state.slots)
        assertEquals(R.string.error_generic, state.errorMessageRes)
    }

    @Test
    fun earlierFailedDeleteRemainsVisibleWhenAnotherProfileDeleteSucceeds() = runTest(dispatcher) {
        val other = existing.copy(id = "other", isActive = false)
        slots.value = listOf(existing, other)
        val releaseFirst = CompletableDeferred<Unit>()
        coEvery { store.delete(other.id) } coAnswers {
            releaseFirst.await()
            throw IOException("first refused")
        }
        coEvery { store.delete(existing.id) } coAnswers {
            releaseFirst.await()
            slots.value = listOf(other)
        }
        model.onDeleteSlot(other.id)
        runCurrent()
        model.onDeleteSlot(existing.id)
        runCurrent()
        assertEquals(listOf(existing, other), state.slots)
        releaseFirst.complete(Unit)
        runCurrent()
        assertEquals(listOf(other), state.slots)
        assertEquals(R.string.error_generic, state.errorMessageRes)

        coEvery { store.delete(other.id) } coAnswers { slots.value = emptyList() }
        model.onDeleteSlot(other.id)
        runCurrent()
        assertEquals(emptyList(), state.slots)
        assertNull(state.errorMessageRes)
    }

    @Test
    fun retryOfOneFailedDeleteDoesNotAcknowledgeAnotherFailedDelete() = runTest(dispatcher) {
        val other = existing.copy(id = "other", isActive = false)
        slots.value = listOf(existing, other)
        coEvery { store.delete(existing.id) } throws IOException("first refused")
        coEvery { store.delete(other.id) } throws IOException("second refused")
        model.onDeleteSlot(existing.id)
        model.onDeleteSlot(other.id)
        runCurrent()
        assertEquals(R.string.error_generic, state.errorMessageRes)

        coEvery { store.delete(other.id) } coAnswers { slots.value = listOf(existing) }
        model.onDeleteSlot(other.id)
        runCurrent()
        assertEquals(listOf(existing), state.slots)
        assertEquals(R.string.error_generic, state.errorMessageRes)

        coEvery { store.delete(existing.id) } coAnswers { slots.value = emptyList() }
        model.onDeleteSlot(existing.id)
        runCurrent()
        assertEquals(emptyList(), state.slots)
        assertNull(state.errorMessageRes)
    }

    @Test
    fun failedEarlierDeleteOfSameProfileDoesNotOverwriteItsSuccessfulRetry() = runTest(dispatcher) {
        val releaseFirst = CompletableDeferred<Unit>()
        var calls = 0
        coEvery { store.delete(existing.id) } coAnswers {
            if (++calls == 1) {
                releaseFirst.await()
                throw IOException("first refused")
            }
            slots.value = emptyList()
        }
        model.onDeleteSlot(existing.id)
        runCurrent()
        model.onDeleteSlot(existing.id)
        runCurrent()
        releaseFirst.complete(Unit)
        runCurrent()
        assertEquals(2, calls)
        assertEquals(emptyList(), state.slots)
        assertNull(state.errorMessageRes)
    }

    @Test
    fun successfulEditRetiresEarlierDeleteErrorBeforeAnotherDeleteRetry() = runTest(dispatcher) {
        val other = existing.copy(id = "other", isActive = false)
        slots.value = listOf(existing, other)
        advanceUntilIdle()
        coEvery { store.delete(existing.id) } throws IOException("first refused")
        model.onDeleteSlot(existing.id)
        runCurrent()
        assertEquals(R.string.error_generic, state.errorMessageRes)

        val renamed = other.copy(name = "renamed")
        coEvery { store.rename(other.id, renamed.name) } coAnswers { slots.value = listOf(existing, renamed) }
        model.onStartEdit(other.id)
        model.onEditDraftChange(assertNotNull(state.editDraft).copy(name = renamed.name))
        model.onSaveEdit()
        runCurrent()
        assertEquals(listOf(existing, renamed), state.slots)
        assertNull(state.editDraft)
        assertNull(state.errorMessageRes)

        coEvery { store.delete(other.id) } throws IOException("second refused")
        model.onDeleteSlot(other.id)
        runCurrent()
        assertEquals(R.string.error_generic, state.errorMessageRes)
        coEvery { store.delete(other.id) } coAnswers { slots.value = listOf(existing) }
        model.onDeleteSlot(other.id)
        runCurrent()
        assertEquals(listOf(existing), state.slots)
        assertNull(state.errorMessageRes)
    }

    @Test
    fun pickerFailureRetiresEarlierDeleteErrorBeforeAnotherDeleteRetry() = runTest(dispatcher) {
        val other = existing.copy(id = "other", isActive = false)
        slots.value = listOf(existing, other)
        coEvery { store.delete(existing.id) } throws IOException("first refused")
        model.onDeleteSlot(existing.id)
        runCurrent()
        assertEquals(R.string.error_generic, state.errorMessageRes)
        model.onImportPickerLaunch(available = false)
        assertEquals(R.string.warp_import_error, state.errorMessageRes)

        coEvery { store.delete(other.id) } throws IOException("second refused")
        model.onDeleteSlot(other.id)
        runCurrent()
        assertEquals(R.string.error_generic, state.errorMessageRes)
        coEvery { store.delete(other.id) } coAnswers { slots.value = listOf(existing) }
        model.onDeleteSlot(other.id)
        runCurrent()
        assertEquals(listOf(existing), state.slots)
        assertNull(state.errorMessageRes)
    }

    @Test
    fun availablePickerDoesNotRetireStillVisibleDeleteError() = runTest(dispatcher) {
        val other = existing.copy(id = "other", isActive = false)
        slots.value = listOf(existing, other)
        coEvery { store.delete(existing.id) } throws IOException("first refused")
        model.onDeleteSlot(existing.id)
        runCurrent()
        assertEquals(R.string.error_generic, state.errorMessageRes)
        model.onImportPickerLaunch(available = true)
        assertEquals(R.string.error_generic, state.errorMessageRes)

        coEvery { store.delete(other.id) } throws IOException("second refused")
        model.onDeleteSlot(other.id)
        runCurrent()
        assertEquals(R.string.error_generic, state.errorMessageRes)
        coEvery { store.delete(other.id) } coAnswers { slots.value = listOf(existing) }
        model.onDeleteSlot(other.id)
        runCurrent()
        assertEquals(listOf(existing), state.slots)
        assertEquals(R.string.error_generic, state.errorMessageRes)

        coEvery { store.delete(existing.id) } coAnswers { slots.value = emptyList() }
        model.onDeleteSlot(existing.id)
        runCurrent()
        assertNull(state.errorMessageRes)
    }

    @Test
    fun pendingDeleteFailurePublishedAfterSuccessfulEditStillRequiresRetry() = runTest(dispatcher) {
        val other = existing.copy(id = "other", isActive = false)
        slots.value = listOf(existing, other)
        advanceUntilIdle()
        val release = CompletableDeferred<Unit>()
        coEvery { store.delete(existing.id) } coAnswers {
            release.await()
            throw IOException("first refused")
        }
        model.onDeleteSlot(existing.id)
        runCurrent()
        model.onStartEdit(other.id)
        model.onSaveEdit()
        runCurrent()
        assertNull(state.editDraft)
        assertNull(state.errorMessageRes)

        release.complete(Unit)
        runCurrent()
        assertEquals(R.string.error_generic, state.errorMessageRes)
        coEvery { store.delete(other.id) } coAnswers { slots.value = listOf(existing) }
        model.onDeleteSlot(other.id)
        runCurrent()
        assertEquals(R.string.error_generic, state.errorMessageRes)
        coEvery { store.delete(existing.id) } coAnswers { slots.value = emptyList() }
        model.onDeleteSlot(existing.id)
        runCurrent()
        assertNull(state.errorMessageRes)
    }

    @Test
    fun deletingAProfileDoesNotAcknowledgeAnUnrelatedActivationFailure() = runTest(dispatcher) {
        val other = existing.copy(id = "other", isActive = false)
        slots.value = listOf(existing, other)
        coEvery { store.delete(other.id) } throws IOException("delete refused")
        model.onDeleteSlot(other.id)
        runCurrent()
        assertEquals(R.string.error_generic, state.errorMessageRes)
        coEvery { store.setActive(existing.id) } throws IOException("activation refused")
        coEvery { store.delete(other.id) } coAnswers { slots.value = listOf(existing) }
        model.onSetActive(existing.id)
        runCurrent()
        assertEquals(R.string.error_generic, state.errorMessageRes)
        model.onDeleteSlot(other.id)
        runCurrent()
        assertEquals(listOf(existing), state.slots)
        assertEquals(R.string.error_generic, state.errorMessageRes)
    }

    @Test
    fun failedDeletionKeepsBothProfilesAndRetryRemovesOnlyTheRequestedOne() = runTest(dispatcher) {
        val second = existing.copy(id = "other", name = "second", isActive = false)
        slots.value = listOf(existing, second)
        advanceUntilIdle()
        coEvery { store.delete(second.id) } throws IOException("write refused")
        model.onDeleteSlot(second.id)
        runCurrent()
        assertEquals(listOf(existing, second), state.slots)
        assertEquals(existing.id, state.activeSlotId)
        assertEquals(R.string.error_generic, state.errorMessageRes)
        assertNull(state.errorMessage)

        coEvery { store.delete(second.id) } coAnswers { slots.value = listOf(existing) }
        model.onDeleteSlot(second.id)
        runCurrent()
        assertEquals(listOf(existing), state.slots)
        assertEquals(existing.id, state.activeSlotId)
        assertNull(state.errorMessageRes)
        coVerify(exactly = 2) { store.delete(second.id) }
        coVerify(exactly = 0) { store.delete(existing.id) }
    }

    @Test
    fun finishingAnEarlierSaveDoesNotCloseAReopenedEditor() = runTest(dispatcher) {
        val finish = CompletableDeferred<Unit>()
        coEvery { store.updateSlot(any(), any(), any(), any(), any()) } coAnswers { finish.await() }
        advanceUntilIdle()
        model.onStartEdit(existing.id)
        model.onSaveEdit()
        runCurrent()
        model.onEditCancel()
        model.onStartEdit(existing.id)
        val reopened = assertNotNull(state.editDraft)
        finish.complete(Unit)
        advanceUntilIdle()

        assertEquals(reopened, state.editDraft)
        coVerify(exactly = 1) { store.updateSlot(existing.id, existing.name, any(), any(), existing.endpointList) }
    }

    @Test
    fun failureFromAnEarlierSaveDoesNotOverwriteAChangedDraftError() = runTest(dispatcher) {
        val finish = CompletableDeferred<Unit>()
        coEvery { store.updateSlot(any(), any(), any(), any(), any()) } coAnswers {
            finish.await()
            throw IOException("old request failed")
        }
        advanceUntilIdle()
        model.onStartEdit(existing.id)
        model.onSaveEdit()
        runCurrent()
        val newer = assertNotNull(state.editDraft).copy(endpoint = "")
        model.onEditDraftChange(newer)
        model.onSaveEdit()
        val validationError = assertNotNull(state.errorMessageRes)
        finish.complete(Unit)
        advanceUntilIdle()

        assertEquals(newer, state.editDraft)
        assertEquals(validationError, state.errorMessageRes)
        assertNull(state.errorMessage)
    }

    @Test
    fun slotDeletedWhileSavingKeepsDraftAndShowsExistingSaveError() = runTest(dispatcher) {
        val finish = CompletableDeferred<Unit>()
        coEvery { store.updateSlot(any(), any(), any(), any(), any()) } coAnswers {
            finish.await()
            throw WarpSlotMissingException()
        }
        advanceUntilIdle()
        model.onStartEdit(existing.id)
        val draft = assertNotNull(state.editDraft)
        model.onSaveEdit()
        runCurrent()
        slots.value = emptyList()
        finish.complete(Unit)
        advanceUntilIdle()
        assertEquals(draft, state.editDraft)
        assertNull(state.errorMessage)
        assertEquals(R.string.error_generic, state.errorMessageRes)
    }

    @Test
    fun missingSlotDuringSavePreservesDraftAndRetryUsesRestoredMetadata() = runTest(dispatcher) {
        advanceUntilIdle()
        assertEquals("migration failed", state.errorMessage)
        model.onSaveEdit()
        coVerify(exactly = 0) { store.updateSlot(any(), any(), any(), any(), any()) }
        model.onStartEdit(existing.id)
        val draft = assertNotNull(state.editDraft)
        slots.value = emptyList()
        advanceUntilIdle()
        assertNull(state.activeSlotId)
        coEvery { store.updateSlot(any(), any(), any(), any(), any()) } throws IOException()
        model.onSaveEdit()
        advanceUntilIdle()
        assertEquals("save failed", state.errorMessage)
        assertEquals(draft, state.editDraft)
        coVerify {
            store.updateSlot(
                existing.id,
                existing.name,
                match { it.accountLicense.isEmpty() && it.allowedIps == WarpConfig.DEFAULT_ALLOWED_IPS },
                null,
                listOf(config.peerEndpoint),
            )
        }
        slots.value = listOf(existing)
        advanceUntilIdle()
        coEvery { store.updateSlot(any(), any(), any(), any(), any()) } returns Unit
        model.onSaveEdit()
        advanceUntilIdle()
        assertNull(state.editDraft)
        assertNull(state.errorMessage)
        coVerify {
            store.updateSlot(
                existing.id,
                existing.name,
                match { it.accountLicense == config.accountLicense },
                null,
                existing.endpointList,
            )
        }
    }

    @Test
    fun malformedProgressAndWriteFailureLeaveGenerationAvailableForRetry() = runTest(dispatcher) {
        val gate = CompletableDeferred<Unit>()
        var attempts = 0
        coEvery { registration.register(any()) } coAnswers {
            val callback = firstArg<(String) -> Unit>()
            callback(if (++attempts == 1) "waiting" else "2/unknown")
            gate.await()
            Result.success(RegisteredWarpConfig(config, "generated"))
        }
        coEvery { store.addSlot(any(), config, "generated", any()) } throws IOException("disk full")
        model.onCancelGenerate()
        model.onGenerate()
        advanceUntilIdle()
        assertTrue(state.isRegistering)
        assertEquals("waiting", state.progressMirror)
        assertEquals(0, state.progressCurrent)
        assertEquals(0, state.progressTotal)
        gate.complete(Unit)
        advanceUntilIdle()
        assertFalse(state.isRegistering)
        assertEquals(listOf(existing), state.slots)
        coEvery { store.addSlot(any(), config, "generated", any()) } returns "new"
        model.onGenerate()
        advanceUntilIdle()
        assertEquals(2, attempts)
        assertEquals(2, state.progressCurrent)
        assertEquals(0, state.progressTotal)
        assertFalse(state.isRegistering)
        coVerify(exactly = 2) { store.addSlot(any(), config, "generated", any()) }
    }

    @Test
    fun importWriteErrorsNeverActivateAnUncommittedSlotAndRetryClearsFailure() = runTest(dispatcher) {
        model.onImportOpenFailed(IOException())
        assertEquals("import failed", state.errorMessage)
        model.onImportOpenFailed(IOException("unreadable"))
        assertEquals("unreadable", state.errorMessage)
        every { importer.import(any()) } returns Result.success(ImportedWarpConfig(config, "ini"))
        coEvery { store.addSlot("local", config, "ini", any()) } throws IOException()
        model.onImportFile({ "copy".byteInputStream() }, "local")
        val failed = model.uiState.first { it.errorMessage == "import failed" }
        assertEquals(0, failed.importSuccessCount)
        coVerify(exactly = 0) { store.setActive(any()) }
        coEvery { store.addSlot("local", config, "ini", any()) } throws IOException("full")
        model.onImportFile({ "copy".byteInputStream() }, "local")
        assertEquals(0, model.uiState.first { it.errorMessage == "full" }.importSuccessCount)
        coEvery { store.addSlot("local", config, "ini", any()) } returns "saved"
        coEvery { store.setActive("saved") } coAnswers {
            slots.value = listOf(existing.copy(id = "saved", isActive = true))
        }
        model.onImportFile({ "copy".byteInputStream() }, "local")
        assertNull(model.uiState.first { it.importSuccessCount == 1 }.errorMessage)
        coVerify(exactly = 1) { store.setActive("saved") }
    }

    @Test
    fun importedSlotDeletedBeforeSelectionDoesNotReportSuccess() = runTest(dispatcher) {
        every { importer.import(any()) } returns Result.success(ImportedWarpConfig(config, "ini"))
        coEvery { store.addSlot("local", config, "ini", any()) } coAnswers {
            slots.value = listOf(existing, existing.copy(id = "saved", isActive = false))
            "saved"
        }
        coEvery { store.setActive("saved") } coAnswers { slots.value = listOf(existing) }
        model.onImportFile({ "copy".byteInputStream() }, "local")
        val failed = model.uiState.first { it.errorMessageRes == R.string.error_generic }
        assertEquals(0, failed.importSuccessCount)
        assertEquals(existing.id, failed.activeSlotId)
        coVerify(exactly = 1) { store.setActive("saved") }
    }

    @Test
    fun importedSlotStillInactiveAfterSelectionDoesNotReportSuccess() = runTest(dispatcher) {
        every { importer.import(any()) } returns Result.success(ImportedWarpConfig(config, "ini"))
        coEvery { store.addSlot("local", config, "ini", any()) } coAnswers {
            slots.value = listOf(existing, existing.copy(id = "saved", isActive = false))
            "saved"
        }
        coEvery { store.setActive("saved") } returns Unit
        model.onImportFile({ "copy".byteInputStream() }, "local")
        val failed = model.uiState.first { it.errorMessageRes == R.string.error_generic }
        assertEquals(0, failed.importSuccessCount)
    }

    @Test
    fun emptySlotsFlowAfterSelectionDoesNotHangOrReportSuccess() = runTest(dispatcher) {
        every { importer.import(any()) } returns Result.success(ImportedWarpConfig(config, "ini"))
        coEvery { store.addSlot("local", config, "ini", any()) } returns "saved"
        coEvery { store.setActive("saved") } coAnswers { every { store.slots() } returns emptyFlow() }
        model.onImportFile({ "copy".byteInputStream() }, "local")
        val failed = model.uiState.first { it.errorMessageRes == R.string.error_generic }
        assertEquals(0, failed.importSuccessCount)
    }

    @Test
    fun importedProfileRemainsAvailableWhenSelectionWriteFailsAndCanBeSelectedAfterRetry() = runTest(dispatcher) {
        val importedConfig = config.copy(privateKey = "imported fixture", peerPublicKey = "different peer")
        val saved = WarpConfigSlot("saved", "local", importedConfig, isActive = false)
        every { importer.import(any()) } returns Result.success(ImportedWarpConfig(importedConfig, "ini"))
        coEvery { store.addSlot("local", importedConfig, "ini", any()) } coAnswers {
            slots.value = listOf(existing, saved)
            saved.id
        }
        coEvery { store.setActive(saved.id) } throws IOException("disk full")
        model.onImportFile({ "copy".byteInputStream() }, "local")
        model.uiState.first { it.slots.any { slot -> slot.id == saved.id } }
        runCurrent()
        val failed = state
        assertEquals(R.string.error_generic, failed.errorMessageRes)
        assertEquals(0, failed.importSuccessCount)
        assertEquals(listOf(existing, saved), failed.slots)
        assertEquals(existing.id, failed.activeSlotId)

        model.onClashYamlRejected()
        assertEquals("Формат Clash не поддерживается", state.errorMessage)
        assertNull(state.errorMessageRes)
        coEvery { store.setActive(saved.id) } throws GeneralSecurityException("keystore unavailable")
        model.onSetActive(saved.id)
        runCurrent()
        assertEquals(R.string.error_generic, state.errorMessageRes)
        model.onImportOpenFailed(IOException("permission revoked"))
        assertEquals("permission revoked", state.errorMessage)
        assertNull(state.errorMessageRes)
        coEvery { store.setActive(saved.id) } throws ProviderException("provider unavailable")
        model.onSetActive(saved.id)
        runCurrent()
        assertEquals(R.string.error_generic, state.errorMessageRes)
        coEvery { store.setActive(saved.id) } coAnswers {
            slots.value = listOf(existing.copy(isActive = false), saved.copy(isActive = true))
        }
        model.onSetActive(saved.id)
        runCurrent()
        assertEquals(saved.id, state.activeSlotId)
        assertNull(state.errorMessageRes)
        assertNull(state.errorMessage)
        assertEquals(0, state.importSuccessCount)
        coVerify(exactly = 1) { store.addSlot("local", importedConfig, "ini", any()) }
        coVerify(exactly = 4) { store.setActive(saved.id) }
    }

    @Test
    fun cooldownTracksSubscribersAndRejectedImportCanBeClearedBySuccessfulSave() = runTest(dispatcher) {
        every { registration.remainingCooldownMs() } returnsMany listOf(2_000L, 1_000L, 0L)
        val collector = backgroundScope.launch { model.cooldownRemainingMs.collect() }
        runCurrent()
        assertEquals(2_000L, model.cooldownRemainingMs.value)
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(1_000L, model.cooldownRemainingMs.value)
        collector.cancel()
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(1_000L, model.cooldownRemainingMs.value)
        model.onClashYamlRejected()
        assertEquals("Формат Clash не поддерживается", state.errorMessage)
        model.onStartEdit(existing.id)
        coEvery { store.updateSlot(any(), any(), any(), any(), any()) } throws IOException("locked")
        model.onSaveEdit()
        runCurrent()
        assertEquals("locked", state.errorMessage)
        assertNotNull(state.editDraft)
        coEvery { store.updateSlot(any(), any(), any(), any(), any()) } returns Unit
        model.onSaveEdit()
        runCurrent()
        assertNull(state.editDraft)
        assertNull(state.errorMessage)
    }
}
