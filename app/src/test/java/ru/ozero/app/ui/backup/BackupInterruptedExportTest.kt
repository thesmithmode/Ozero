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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import ru.ozero.corebackup.AppBackupManager
import ru.ozero.corebackup.AppBackupSerializer
import ru.ozero.corebackup.BackupCategory
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BackupInterruptedExportTest {
    private val dispatcher = StandardTestDispatcher()
    private val manager = mockk<AppBackupManager>()
    private val resolver = mockk<ContentResolver>()
    private val context = mockk<Context> { every { contentResolver } returns resolver }
    private val first = mockk<Uri>(relaxed = true)
    private val second = mockk<Uri>(relaxed = true)
    private val general = setOf(BackupCategory.GENERAL_SETTINGS)
    private val all = BackupCategory.ALL

    @BeforeEach
    fun setUp() = Dispatchers.setMain(dispatcher)

    @AfterEach
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun partialWriteAndCloseFailureKeepTheOriginalErrorAndDoNotReplayTheFirstSelection() =
        runTest(dispatcher) {
            val model = BackupViewModel(manager, dispatcher)
            val broken = InterruptedOutput(IOException("storage full"), failClose = true)
            prepareFailure(model, broken)
            assertTrue(model.durableBlocked.value)
            assertNull(model.requestExportDocument())
            advanceUntilIdle()

            assertEquals(1, broken.size())
            assertEquals(1, broken.closeCount)
            assertEquals(BackupUiState.Error("storage full"), model.uiState.value)
            val failure = assertNotNull(model.receipt.value)
            assertEquals(model.uiState.value, failure.state)
            assertFalse(model.durableBlocked.value)
            assertNull(model.requestExportDocument())
            model.dismissReceipt(failure.id)
            assertFalse(model.durableBlocked.value)

            retry(model)
            assertTrue(model.durableBlocked.value)
            advanceUntilIdle()
            val success = assertNotNull(model.receipt.value)
            model.dismissReceipt(failure.id)
            assertIs<BackupUiState.ExportSuccess>(model.uiState.value)
            assertEquals(success, model.receipt.value)
            assertEquals(model.uiState.value, success.state)
            assertFalse(model.durableBlocked.value)
            assertNull(model.requestExportDocument())
            assertEquals(1, broken.size())
            assertEquals(1, broken.closeCount)
            verifyRetry()
        }

    @Test
    fun providerCancellationClosesThePartialFileAndReleasesThePickerWithoutSuccess() = runTest(dispatcher) {
        val model = BackupViewModel(manager, dispatcher)
        val broken = InterruptedOutput(CancellationException("document cancelled"))
        prepareFailure(model, broken)
        advanceUntilIdle()

        assertEquals(1, broken.size())
        assertEquals(1, broken.closeCount)
        assertIs<BackupUiState.Idle>(model.uiState.value)
        assertNull(model.receipt.value)
        assertFalse(model.durableBlocked.value)
        retry(model)
        advanceUntilIdle()
        assertIs<BackupUiState.ExportSuccess>(model.uiState.value)
        verifyRetry()
    }

    @Test
    fun failedCloseAfterFullReadAllowsOnlyTheReplacementToBeRestored() = runTest(dispatcher) {
        val model = BackupViewModel(manager, dispatcher)
        val oldData = AppBackupSerializer.deserialize("""{"version":3,"settings":{"autoStart":true}}""")
        val failed = object : ByteArrayInputStream(AppBackupSerializer.serialize(oldData).toByteArray()) {
            override fun close() {
                super.close()
                throw IOException("provider close failed")
            }
        }
        every { resolver.openInputStream(first) } returns failed
        assertNotNull(model.requestImportDocument())
        model.completeImportDocument(context, first)
        advanceUntilIdle()

        assertEquals(0, failed.available())
        assertEquals("provider close failed", assertIs<BackupUiState.Error>(model.uiState.value).message)
        assertNull(model.preview.value)
        val error = assertNotNull(model.receipt.value)
        model.confirmImport(general)
        advanceUntilIdle()
        coVerify(exactly = 0) { manager.import(any(), any()) }

        model.dismissReceipt(error.id)
        val input = ByteArrayInputStream(AppBackupSerializer.serialize(data).toByteArray())
        every { resolver.openInputStream(second) } returns input
        coEvery { manager.import(data, general) } returns Unit
        assertNotNull(model.requestImportDocument())
        model.completeImportDocument(context, second)
        advanceUntilIdle()
        val preview = assertNotNull(model.preview.value)
        model.dismissReceipt(error.id)
        assertEquals(preview, model.preview.value)
        model.confirmPreview(preview.id, general)
        advanceUntilIdle()
        assertIs<BackupUiState.ImportSuccess>(model.uiState.value)
        assertNull(model.preview.value)
        coVerify(exactly = 1) { manager.import(data, general) }
        coVerify(exactly = 0) { manager.import(oldData, any()) }
    }

    private val replacement = ByteArrayOutputStream()
    private val data = AppBackupSerializer.deserialize("""{"version":3,"settings":{"autoStart":false}}""")

    private fun prepareFailure(model: BackupViewModel, output: InterruptedOutput) {
        every { resolver.openOutputStream(first, "wt") } returns output
        coEvery { manager.export(general) } returns data
        assertNotNull(model.requestExportDocument())
        model.completeExportDocument(context, first, general)
    }

    private fun retry(model: BackupViewModel) {
        every { resolver.openOutputStream(second, "wt") } returns replacement
        coEvery { manager.export(all) } returns data
        assertNotNull(model.requestExportDocument())
        model.completeExportDocument(context, second, all)
    }

    private fun verifyRetry() {
        assertEquals(data, AppBackupSerializer.deserializeAuto(replacement.toByteArray()))
        coVerify(exactly = 1) { manager.export(general) }
        coVerify(exactly = 1) { manager.export(all) }
        verify(exactly = 1) { resolver.openOutputStream(first, "wt") }
        verify(exactly = 1) { resolver.openOutputStream(second, "wt") }
    }

    private class InterruptedOutput(
        private val failure: Exception,
        private val failClose: Boolean = false,
    ) : ByteArrayOutputStream() {
        var closeCount = 0
            private set

        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            super.write(bytes, offset, 1)
            throw failure
        }

        override fun close() {
            closeCount++
            super.close()
            if (failClose) throw IOException("close failed")
        }
    }
}
