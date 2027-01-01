package ru.ozero.app.ui.settings.engines

import androidx.lifecycle.viewModelScope
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import ru.ozero.enginewarp.ImportedWarpConfig
import ru.ozero.enginewarp.RegisteredWarpConfig
import ru.ozero.enginewarp.WarpAutoConfig
import ru.ozero.enginewarp.WarpConfig
import ru.ozero.enginewarp.WarpConfigSlot
import ru.ozero.enginewarp.WarpConfigSlotStore
import ru.ozero.enginewarp.WarpFileImporter
import java.io.IOException
import java.io.InputStream
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class WarpProfileConnectionRecoveryTest {
    private val config = WarpConfig(
        privateKey = "private",
        publicKey = "public",
        peerPublicKey = "peer",
        peerEndpoint = "192.0.2.1:2408",
        interfaceAddressV4 = "10.0.0.1",
        interfaceAddressV6 = "::/128",
        accountLicense = "license",
        allowedIps = listOf("10.1.0.0/16"),
    )
    private val original = WarpConfigSlot(
        id = "primary",
        name = "Current",
        config = config,
        isActive = true,
        endpointList = listOf(config.peerEndpoint, "192.0.2.2:2408"),
    )
    private val slots = MutableStateFlow(listOf(original))
    private val store = mockk<WarpConfigSlotStore>()
    private val replacement = config.copy(peerEndpoint = "192.0.2.10:2408")
    private val importer = object : WarpFileImporter {
        override fun import(stream: InputStream): Result<ImportedWarpConfig> {
            val ini = stream.bufferedReader().use { it.readText() }
            if (ini.isBlank()) return Result.failure(IOException())
            return Result.success(ImportedWarpConfig(replacement, ini))
        }
    }
    private var polls = 0
    private var attempts = 0
    private var stallFirstAttempt = false
    private val registration = object : WarpAutoConfig {
        override fun remainingCooldownMs(): Long = (2_000L - 1_000L * polls++).coerceAtLeast(0L)

        override suspend fun register(onProgress: ((String) -> Unit)?): Result<RegisteredWarpConfig> {
            attempts++
            if (stallFirstAttempt && attempts == 1) {
                onProgress?.invoke("waiting")
                delay(100)
                onProgress?.invoke("2/?")
                awaitCancellation()
            }
            return Result.success(RegisteredWarpConfig(replacement, "generated"))
        }
    }
    private lateinit var model: WarpEngineSettingsViewModel

    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(StandardTestDispatcher())
        every { store.slots() } returns slots
        coEvery { store.migrateIfNeeded() } returns Unit
        model = WarpEngineSettingsViewModel(store, registration, importer)
    }

    @AfterEach
    fun tearDown() {
        model.viewModelScope.cancel()
        Dispatchers.resetMain()
    }

    @Test
    fun lostSlotKeepsDraftAndRetryRestoresOnlyItsOwnMetadata() = runTest {
        runCurrent()
        model.onStartEdit(original.id)
        val editedMtu = config.mtu + 1
        val draft = assertNotNull(model.uiState.value.editDraft).copy(name = "  ", mtu = editedMtu.toString())
        model.onEditDraftChange(draft)
        val other = original.copy(id = "other", config = replacement)
        slots.value = listOf(other)
        runCurrent()
        coEvery { store.updateSlot(any(), any(), any(), any(), any()) } throws IOException()
        model.onSaveEdit()
        runCurrent()
        assertEquals("save failed", model.uiState.value.errorMessage)
        assertEquals(draft, model.uiState.value.editDraft)
        assertEquals(other.id, model.uiState.value.activeSlotId)
        coVerify {
            store.updateSlot(
                original.id,
                "WARP",
                match {
                    it.mtu == editedMtu &&
                        it.accountLicense.isEmpty() &&
                        it.allowedIps == WarpConfig.DEFAULT_ALLOWED_IPS
                },
                null,
                listOf(config.peerEndpoint),
            )
        }

        slots.value = listOf(other, original.copy(isActive = false))
        runCurrent()
        coEvery { store.updateSlot(any(), any(), any(), any(), any()) } returns Unit
        model.onSaveEdit()
        runCurrent()
        assertNull(model.uiState.value.editDraft)
        assertNull(model.uiState.value.errorMessage)
        model.onSaveEdit()
        runCurrent()
        coVerify(exactly = 1) {
            store.updateSlot(
                original.id,
                "WARP",
                match {
                    it.mtu == editedMtu &&
                        it.accountLicense == config.accountLicense &&
                        it.allowedIps == config.allowedIps
                },
                null,
                original.endpointList,
            )
        }
        coVerify(exactly = 0) { store.rename(any(), any()) }
        assertEquals(other.id, model.uiState.value.activeSlotId)
    }

    @Test
    fun migrationErrorStillAllowsReadingSlotsAndRejectingUnreadableFiles() = runTest {
        coEvery { store.migrateIfNeeded() } throws IOException()
        model.viewModelScope.cancel()
        model = WarpEngineSettingsViewModel(store, registration, importer)
        runCurrent()
        assertEquals("migration failed", model.uiState.value.errorMessage)
        assertEquals(original.id, model.uiState.value.activeSlotId)
        model.onClashYamlRejected()
        assertEquals("Формат Clash не поддерживается", model.uiState.value.errorMessage)
        model.onImportOpenFailed(IOException("permission revoked"))
        assertEquals("permission revoked", model.uiState.value.errorMessage)
        model.onImportOpenFailed(IOException())
        assertEquals("import failed", model.uiState.value.errorMessage)
        assertEquals(0, attempts)
        coVerify(exactly = 0) { store.addSlot(any(), any(), any(), any()) }
    }

    @Test
    fun failedImportDoesNotActivateUntilRetryCommits() = runTest {
        runCurrent()
        model.onImportFile({ "".byteInputStream() })
        model.uiState.first { it.errorMessage == "import failed" }
        coVerify(exactly = 0) { store.addSlot(any(), any(), any(), any()) }

        coEvery { store.addSlot(any(), replacement, "ini", any()) } throws IOException("disk full")
        model.onImportFile({ "ini".byteInputStream() }, "  ")
        val failed = model.uiState.first { it.errorMessage == "disk full" }
        assertEquals(0, failed.importSuccessCount)
        assertEquals(original.id, failed.activeSlotId)
        coVerify(exactly = 0) { store.setActive(any()) }

        coEvery { store.addSlot("Backup", replacement, "ini", any()) } throws IOException()
        model.onImportFile({ "ini".byteInputStream() }, " Backup ")
        val unavailable = model.uiState.first { it.errorMessage == "import failed" }
        assertEquals(0, unavailable.importSuccessCount)
        assertEquals(original.id, unavailable.activeSlotId)
        coVerify(exactly = 0) { store.setActive(any()) }

        coEvery { store.addSlot("Backup", replacement, "ini", any()) } returns "saved"
        coEvery { store.setActive("saved") } answers {
            slots.value = listOf(original.copy(isActive = false), original.copy(id = "saved", config = replacement))
        }
        model.onImportFile({ "ini".byteInputStream() }, " Backup ")
        val saved = model.uiState.first { it.activeSlotId == "saved" && it.importSuccessCount == 1 }
        assertEquals(1, saved.importSuccessCount)
        assertNull(saved.errorMessage)
        coVerify(exactly = 1) { store.setActive("saved") }
    }

    @Test
    fun interruptedRegistrationCanRetryWithoutConcurrentlyPersistingTwoProfiles() = runTest {
        stallFirstAttempt = true
        runCurrent()
        model.onGenerate()
        runCurrent()
        assertEquals("waiting", model.uiState.value.progressMirror)
        assertEquals(0, model.uiState.value.progressCurrent)
        assertEquals(0, model.uiState.value.progressTotal)
        model.onGenerate()
        advanceTimeBy(100)
        runCurrent()
        assertEquals(1, attempts)
        assertEquals(2, model.uiState.value.progressCurrent)
        assertEquals(0, model.uiState.value.progressTotal)
        model.onCancelGenerate()
        runCurrent()
        model.onCancelGenerate()
        assertNull(model.uiState.value.progressMirror)
        assertFalse(model.uiState.value.isRegistering)
        coVerify(exactly = 0) { store.addSlot(any(), any(), any(), any()) }
        coEvery { store.addSlot(any(), replacement, "generated", any()) } returns "new"
        model.onGenerate()
        assertTrue(model.uiState.value.isRegistering)
        runCurrent()
        assertEquals(2, attempts)
        assertFalse(model.uiState.value.isRegistering)
        coVerify(exactly = 1) { store.addSlot(any(), replacement, "generated", any()) }
    }

    @Test
    fun cancelledRegistrationCannotClearOrCancelItsReplacement() = runTest {
        val oldCleanup = CompletableDeferred<Unit>()
        var starts = 0
        var stops = 0
        val pending = object : WarpAutoConfig by registration {
            override suspend fun register(onProgress: ((String) -> Unit)?): Result<RegisteredWarpConfig> {
                val attempt = ++starts
                onProgress?.invoke("$attempt/3")
                try {
                    awaitCancellation()
                } finally {
                    if (attempt == 1) withContext(NonCancellable) { oldCleanup.await() }
                    stops++
                }
            }
        }
        model.viewModelScope.cancel()
        model = WarpEngineSettingsViewModel(store, pending, importer)
        model.onGenerate()
        runCurrent()
        model.onCancelGenerate()
        model.onGenerate()
        runCurrent()
        assertEquals("2/3", model.uiState.value.progressMirror)

        oldCleanup.complete(Unit)
        runCurrent()
        assertTrue(model.uiState.value.isRegistering)
        assertEquals("2/3", model.uiState.value.progressMirror)
        model.onGenerate()
        runCurrent()
        assertEquals(2, starts)
        model.onCancelGenerate()
        runCurrent()
        assertEquals(2, stops)
        assertFalse(model.uiState.value.isRegistering)
        assertNull(model.uiState.value.progressMirror)
        coVerify(exactly = 0) { store.addSlot(any(), any(), any(), any()) }
    }

    @Test
    fun clearingModelDuringGenerationCancelsPendingWriteAndKeepsSelectionOnReopen() = runTest {
        val generated = original.copy(id = "generated", config = replacement, isActive = false)
        coEvery { store.addSlot(any(), replacement, "generated", any()) } coAnswers {
            delay(1_000)
            slots.value = listOf(original, generated)
            generated.id
        }
        runCurrent()
        model.onGenerate()
        runCurrent()
        coVerify(exactly = 1) { store.addSlot(any(), replacement, "generated", any()) }
        assertTrue(model.uiState.value.isRegistering)

        model.viewModelScope.cancel()
        model = WarpEngineSettingsViewModel(store, registration, importer)
        advanceTimeBy(1_000)
        runCurrent()
        val reopened = model.uiState.value
        assertEquals(listOf(original), reopened.slots)
        assertEquals(original.id, reopened.activeSlotId)
        assertFalse(reopened.isRegistering)
        assertNull(reopened.errorMessageRes)
        assertNull(reopened.errorMessage)
        coVerify(exactly = 0) { store.setActive(any()) }
    }

    @Test
    fun failedRegistrationWriteLeavesActiveProfileUntouchedAndAllowsFreshAttempt() = runTest {
        runCurrent()
        coEvery { store.addSlot(any(), replacement, "generated", any()) } throws IOException("disk full")
        model.onGenerate()
        runCurrent()
        assertFalse(model.uiState.value.isRegistering)
        assertEquals(original.id, model.uiState.value.activeSlotId)
        assertEquals(listOf(original), model.uiState.value.slots)

        val generated = original.copy(id = "generated", config = replacement, isActive = false)
        coEvery { store.addSlot(any(), replacement, "generated", any()) } answers {
            slots.value = listOf(original, generated)
            generated.id
        }
        model.onGenerate()
        runCurrent()
        assertEquals(listOf(original, generated), model.uiState.value.slots)
        assertEquals(original.id, model.uiState.value.activeSlotId)
        coVerify(exactly = 2) { store.addSlot(any(), replacement, "generated", any()) }
        coVerify(exactly = 0) { store.setActive(any()) }
    }

    @Test
    fun cooldownStopsWhenScreenClosesAndRefreshesOnReturn() = runTest {
        runCurrent()
        assertEquals(0, polls)
        val observer = backgroundScope.launch { model.cooldownRemainingMs.collect() }
        runCurrent()
        assertEquals(2_000L, model.cooldownRemainingMs.value)
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(1_000L, model.cooldownRemainingMs.value)
        observer.cancel()
        runCurrent()
        advanceTimeBy(5_000)
        assertEquals(2, polls)
        backgroundScope.launch { model.cooldownRemainingMs.collect() }
        runCurrent()
        assertEquals(3, polls)
        assertEquals(0L, model.cooldownRemainingMs.value)
    }
}
