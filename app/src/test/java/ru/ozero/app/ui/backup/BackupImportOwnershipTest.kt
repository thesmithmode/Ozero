package ru.ozero.app.ui.backup

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import ru.ozero.corebackup.AppBackupManager
import ru.ozero.corebackup.BackupCategory
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertIs

@OptIn(ExperimentalCoroutinesApi::class)
class BackupImportOwnershipTest {
    private val dispatcher = StandardTestDispatcher()
    private val manager = mockk<AppBackupManager>(relaxUnitFun = true)
    private val resolver = mockk<ContentResolver>()
    private val context = mockk<Context> { every { contentResolver } returns resolver }
    private val uri = mockk<Uri>(relaxed = true)
    private val categories = setOf(BackupCategory.GENERAL_SETTINGS)
    private val legacy = """{"version":1,"settings":{"ipv6Enabled":false}}"""
    private val vm = BackupViewModel(manager, dispatcher)

    @BeforeEach
    fun setup() = Dispatchers.setMain(dispatcher)

    @AfterEach
    fun cleanup() = Dispatchers.resetMain()

    private fun beginImport(json: String) {
        every { resolver.openInputStream(uri) } returns json.byteInputStream()
        vm.beginImport(context, uri)
    }

    @Test
    fun failedReplacementInvalidatesEarlierPreview() = runTest(dispatcher) {
        beginImport(legacy)
        advanceUntilIdle()
        assertEquals(BackupUiState.PendingImport(categories), vm.uiState.value)
        beginImport("""{"version":999}""")
        advanceUntilIdle()
        val error = assertIs<BackupUiState.Error>(vm.uiState.value)
        vm.confirmImport(categories)
        advanceUntilIdle()
        coVerify(exactly = 0) { manager.import(any(), any()) }
        assertEquals(error, vm.uiState.value)
    }

    @Test
    fun doubleConfirmationConsumesLegacyPreviewOnceEvenWhenPersistenceSuspends() = runTest(dispatcher) {
        val release = CompletableDeferred<Unit>()
        coEvery { manager.import(any(), categories) } coAnswers { release.await() }
        beginImport(legacy)
        advanceUntilIdle()
        vm.confirmImport(categories)
        vm.confirmImport(categories)
        advanceUntilIdle()
        assertEquals(BackupUiState.InProgress, vm.uiState.value)
        release.complete(Unit)
        advanceUntilIdle()
        coVerify(exactly = 1) {
            manager.import(match { it.version == 1 && it.settings.ipv6Enabled == false }, categories)
        }
        assertEquals(BackupUiState.ImportSuccess, vm.uiState.value)
    }

    @Test
    fun failedCommitCannotConsumeNewerPreview() = runTest(dispatcher) {
        val release = CompletableDeferred<Unit>()
        coEvery { manager.import(any(), categories) } coAnswers {
            release.await()
            throw IOException("failed")
        }
        beginImport(legacy)
        advanceUntilIdle()
        vm.confirmImport(categories)
        advanceUntilIdle()
        beginImport("""{"version":2,"settings":{"hostsMode":"OFF"}}""")
        advanceUntilIdle()
        val dns = setOf(BackupCategory.DNS_HOSTS)
        assertEquals(BackupUiState.PendingImport(dns), vm.uiState.value)
        release.complete(Unit)
        advanceUntilIdle()
        assertEquals(BackupUiState.PendingImport(dns), vm.uiState.value)
        vm.confirmImport(dns)
        advanceUntilIdle()
        coVerify(exactly = 1) { manager.import(match { it.version == 2 }, dns) }
    }

    @Test
    fun cancelledQueuedPreviewNeverOpensTheProvider() = runTest(dispatcher) {
        beginImport(legacy)
        vm.cancelImport()
        advanceUntilIdle()
        verify(exactly = 0) { resolver.openInputStream(any()) }
        assertEquals(BackupUiState.Idle, vm.uiState.value)
    }

    @Test
    fun cancelledPersistenceReleasesPreviewForFreshAttempt() = runTest(dispatcher) {
        coEvery { manager.import(any(), categories) } throws CancellationException()
        beginImport(legacy)
        advanceUntilIdle()
        vm.confirmImport(categories)
        advanceUntilIdle()
        assertEquals(BackupUiState.Idle, vm.uiState.value)
        vm.confirmImport(categories)
        advanceUntilIdle()
        coVerify(exactly = 1) { manager.import(any(), any()) }
        beginImport(legacy)
        advanceUntilIdle()
        assertEquals(BackupUiState.PendingImport(categories), vm.uiState.value)
    }
}
