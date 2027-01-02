package ru.ozero.app.ui.backup

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import ru.ozero.corebackup.AppBackupData
import ru.ozero.corebackup.AppBackupManager
import ru.ozero.corebackup.AppBackupSerializer
import ru.ozero.corebackup.BackupCategory
import ru.ozero.corebackup.BackupSettings
import ru.ozero.corebackup.BackupUrnetwork
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.ByteArrayOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BackupViewModelOwnershipMatrixTest {
    private val dispatcher = StandardTestDispatcher()
    private val manager = mockk<AppBackupManager>(relaxed = true)
    private val uri = mockk<Uri>(relaxed = true)
    private val general = setOf(BackupCategory.GENERAL_SETTINGS)

    @BeforeEach
    fun setUp() = Dispatchers.setMain(dispatcher)

    @AfterEach
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun `superseded parse never reads its document or publishes its preview`() = runTest(dispatcher) {
        val vm = BackupViewModel(manager, dispatcher)
        val first = context { error("The superseded document must not be opened") }
        val second = backup("en")
        vm.beginImport(first, uri)
        vm.beginImport(context { encoded(second).inputStream() }, uri)
        advanceUntilIdle()
        assertEquals(BackupUiState.PendingImport(general), vm.uiState.value)
        vm.confirmPreview(assertNotNull(vm.preview.value).id, general)
        advanceUntilIdle()
        coVerify(exactly = 1) { manager.import(second, general) }
        assertIs<BackupUiState.ImportSuccess>(vm.uiState.value)
    }

    @Test
    fun `a newer request admitted while the prior provider is reading owns the preview`() = runTest(dispatcher) {
        val vm = BackupViewModel(manager, dispatcher)
        val old = backup("fr")
        val newest = backup("ja")
        var replacementStarted = false
        val stream = object : FilterInputStream(encoded(old).inputStream()) {
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                if (!replacementStarted) {
                    replacementStarted = true
                    vm.beginImport(context { encoded(newest).inputStream() }, uri)
                }
                return super.read(bytes, offset, length)
            }
        }
        vm.beginImport(context { stream }, uri)
        advanceUntilIdle()
        assertTrue(replacementStarted)
        assertEquals(BackupUiState.PendingImport(general), vm.uiState.value)
        vm.confirmPreview(assertNotNull(vm.preview.value).id, general)
        advanceUntilIdle()
        coVerify(exactly = 0) { manager.import(old, any()) }
        coVerify(exactly = 1) { manager.import(newest, general) }
    }

    @Test
    fun `cancelling an active document read does not restore its preview when the provider returns`() =
        runTest(dispatcher) {
            val vm = BackupViewModel(manager, dispatcher)
            val old = backup("fr")
            var cancelled = false
            var closed = false
            val stream = object : FilterInputStream(encoded(old).inputStream()) {
                override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                    if (!cancelled) {
                        cancelled = true
                        vm.cancelImport()
                    }
                    return super.read(bytes, offset, length)
                }

                override fun close() {
                    closed = true
                    super.close()
                }
            }
            vm.beginImport(context { stream }, uri)
            advanceUntilIdle()
            assertTrue(cancelled && closed)
            assertIs<BackupUiState.Idle>(vm.uiState.value)
            assertNull(vm.preview.value)
            assertNull(vm.receipt.value)
            vm.confirmImport(general)
            coVerify(exactly = 0) { manager.import(any(), any()) }

            val next = backup("ja")
            vm.beginImport(context { encoded(next).inputStream() }, uri)
            advanceUntilIdle()
            vm.confirmPreview(assertNotNull(vm.preview.value).id, general)
            advanceUntilIdle()
            coVerify(exactly = 1) { manager.import(next, general) }
        }

    @Test
    fun `cancelled restore releases admission without consuming a newer preview`() = runTest(dispatcher) {
        val vm = BackupViewModel(manager, dispatcher)
        val first = backup("fr")
        val next = backup("en")
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        coEvery { manager.import(first, general) } coAnswers {
            entered.complete(Unit)
            release.await()
            throw CancellationException("fixture cancellation")
        }
        try {
            vm.beginImport(context { encoded(first).inputStream() }, uri)
            advanceUntilIdle()
            vm.confirmPreview(assertNotNull(vm.preview.value).id, general)
            runCurrent()
            assertTrue(entered.isCompleted)
            vm.beginImport(context { encoded(next).inputStream() }, uri)
            advanceUntilIdle()
            val nextPreview = assertNotNull(vm.preview.value)
            assertTrue(vm.durableBlocked.value)
            release.complete(Unit)
            advanceUntilIdle()
            assertEquals(nextPreview, vm.preview.value)
            assertFalse(vm.durableBlocked.value)
            assertNull(vm.receipt.value)
            vm.confirmPreview(nextPreview.id, general)
            advanceUntilIdle()
            coVerify(exactly = 1) { manager.import(next, general) }
            assertIs<BackupUiState.ImportSuccess>(vm.uiState.value)
        } finally {
            release.complete(Unit)
            advanceUntilIdle()
        }
    }

    @Test
    fun `cancelled older restore keeps newer error until its acknowledgement`() = runTest(dispatcher) {
        val vm = BackupViewModel(manager, dispatcher)
        val first = backup("fr")
        val next = backup("en")
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        coEvery { manager.import(first, general) } coAnswers {
            entered.complete(Unit)
            release.await()
            throw CancellationException("fixture cancellation")
        }
        try {
            vm.beginImport(context { encoded(first).inputStream() }, uri)
            advanceUntilIdle()
            val oldPreview = assertNotNull(vm.preview.value).id
            vm.confirmPreview(oldPreview, general)
            runCurrent()
            assertTrue(entered.isCompleted)
            vm.beginImport(context { "invalid archive".byteInputStream() }, uri)
            advanceUntilIdle()
            val failure = assertNotNull(vm.receipt.value)
            assertIs<BackupUiState.Error>(failure.state)
            release.complete(Unit)
            advanceUntilIdle()
            assertEquals(failure, vm.receipt.value)
            assertEquals(failure.state, vm.uiState.value)
            assertFalse(vm.durableBlocked.value)
            vm.confirmPreview(oldPreview, general)
            vm.dismissReceipt(failure.id)
            assertNull(vm.receipt.value)
            assertIs<BackupUiState.Idle>(vm.uiState.value)

            vm.beginImport(context { encoded(next).inputStream() }, uri)
            advanceUntilIdle()
            vm.confirmPreview(assertNotNull(vm.preview.value).id, general)
            advanceUntilIdle()
            coVerify(exactly = 1) { manager.import(first, general) }
            coVerify(exactly = 1) { manager.import(next, general) }
            assertIs<BackupUiState.ImportSuccess>(vm.uiState.value)
        } finally {
            release.complete(Unit)
            advanceUntilIdle()
        }
    }

    @Test
    fun `parse error and completed restore keep separate receipts and dismissal identities`() = runTest(dispatcher) {
        val vm = BackupViewModel(manager, dispatcher)
        val first = backup("fr")
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        coEvery { manager.import(first, general) } coAnswers {
            entered.complete(Unit)
            release.await()
        }
        try {
            vm.beginImport(context { encoded(first).inputStream() }, uri)
            advanceUntilIdle()
            vm.confirmPreview(assertNotNull(vm.preview.value).id, general)
            runCurrent()
            assertTrue(entered.isCompleted)
            vm.beginImport(context { "not a backup".byteInputStream() }, uri)
            advanceUntilIdle()
            val parseReceipt = assertNotNull(vm.receipt.value)
            assertIs<BackupUiState.Error>(parseReceipt.state)
            release.complete(Unit)
            advanceUntilIdle()
            val restoreReceipt = assertNotNull(vm.receipt.value)
            assertIs<BackupUiState.ImportSuccess>(restoreReceipt.state)
            assertTrue(parseReceipt.id != restoreReceipt.id)
            vm.dismissReceipt(restoreReceipt.id)
            assertEquals(parseReceipt, vm.receipt.value)
            vm.dismissReceipt(parseReceipt.id)
            assertNull(vm.receipt.value)
            assertIs<BackupUiState.Idle>(vm.uiState.value)
        } finally {
            release.complete(Unit)
            advanceUntilIdle()
        }
    }

    @Test
    fun `only the current picker failure may replace idle state and retry opens a new document`() =
        runTest(dispatcher) {
            val vm = BackupViewModel(manager, dispatcher)
            val stale = assertNotNull(vm.requestExportDocument())
            vm.beginImport(context { encoded(backup("en")).inputStream() }, uri)
            advanceUntilIdle()
            val preview = assertNotNull(vm.preview.value)
            vm.abandonDocumentRequest(stale, unavailable = true)
            advanceUntilIdle()
            assertEquals(preview, vm.preview.value)
            assertEquals(BackupUiState.PendingImport(general), vm.uiState.value)
            assertNull(vm.receipt.value)

            vm.cancelPreview(preview.id)
            val current = assertNotNull(vm.requestImportDocument())
            vm.abandonDocumentRequest(current, unavailable = true)
            advanceUntilIdle()
            val error = assertNotNull(vm.receipt.value)
            assertEquals(BackupUiState.PickerUnavailable, error.state)
            vm.dismissReceipt(error.id)
            vm.abandonDocumentRequest(current, unavailable = true)
            advanceUntilIdle()
            assertIs<BackupUiState.Idle>(vm.uiState.value)
            assertNull(vm.receipt.value)

            val retry = backup("ru")
            assertNotNull(vm.requestImportDocument())
            vm.completeImportDocument(context { encoded(retry).inputStream() }, uri)
            advanceUntilIdle()
            vm.confirmPreview(assertNotNull(vm.preview.value).id, general)
            advanceUntilIdle()
            coVerify(exactly = 1) { manager.import(retry, general) }
            assertIs<BackupUiState.ImportSuccess>(vm.uiState.value)
        }

    @Test
    fun `cancelled picker consumes its request and cannot authorize a late selection`() = runTest(dispatcher) {
        val vm = BackupViewModel(manager, dispatcher)
        val document = context { encoded(backup("ru")).inputStream() }
        val first = assertNotNull(vm.requestImportDocument())
        vm.abandonDocumentRequest(first + 1)
        assertNull(vm.requestExportDocument())
        vm.completeImportDocument(document, null)
        assertIs<BackupUiState.Idle>(vm.uiState.value)
        vm.completeImportDocument(document, uri)
        advanceUntilIdle()
        assertIs<BackupUiState.Idle>(vm.uiState.value)
        vm.abandonDocumentRequest(assertNotNull(vm.requestExportDocument()))
        vm.completeExportDocument(document, uri, general)
        advanceUntilIdle()
        coVerify(exactly = 0) { manager.export(any()) }
    }

    @Test
    fun `cancelled visible export leaves no receipt and a later export can finish`() = runTest(dispatcher) {
        val vm = BackupViewModel(manager, dispatcher)
        val output = ByteArrayOutputStream()
        val resolver = mockk<ContentResolver>()
        every { resolver.openOutputStream(uri, "wt") } returns output
        val destination = mockk<Context> { every { contentResolver } returns resolver }
        val data = backup("en")
        var attempts = 0
        coEvery { manager.export(general) } coAnswers {
            if (++attempts == 1) throw CancellationException("fixture cancellation")
            data
        }
        vm.export(destination, uri, general)
        advanceUntilIdle()
        assertIs<BackupUiState.Idle>(vm.uiState.value)
        assertNull(vm.receipt.value)
        assertFalse(vm.durableBlocked.value)
        assertEquals(0, output.size())

        vm.export(destination, uri, general)
        advanceUntilIdle()
        assertIs<BackupUiState.ExportSuccess>(vm.uiState.value)
        assertEquals(data, AppBackupSerializer.deserializeAuto(output.toByteArray()))
        coVerify(exactly = 2) { manager.export(general) }
    }

    @Test
    fun `cancelled visible restore clears its preview and can be deliberately retried`() = runTest(dispatcher) {
        val vm = BackupViewModel(manager, dispatcher)
        val data = backup("fr")
        var attempts = 0
        coEvery { manager.import(data, general) } coAnswers {
            if (++attempts == 1) throw CancellationException("fixture cancellation")
        }
        vm.beginImport(context { encoded(data).inputStream() }, uri)
        advanceUntilIdle()
        val oldPreview = assertNotNull(vm.preview.value).id
        vm.confirmPreview(oldPreview, general)
        advanceUntilIdle()
        assertIs<BackupUiState.Idle>(vm.uiState.value)
        assertNull(vm.preview.value)
        assertNull(vm.receipt.value)
        assertFalse(vm.durableBlocked.value)
        vm.confirmPreview(oldPreview, general)
        advanceUntilIdle()
        assertEquals(1, attempts)

        vm.beginImport(context { encoded(data).inputStream() }, uri)
        advanceUntilIdle()
        vm.confirmPreview(assertNotNull(vm.preview.value).id, general)
        advanceUntilIdle()
        assertIs<BackupUiState.ImportSuccess>(vm.uiState.value)
        coVerify(exactly = 2) { manager.import(data, general) }
    }

    @Test
    fun `wrong picker result does not consume the outstanding export request`() = runTest(dispatcher) {
        val vm = BackupViewModel(manager, dispatcher)
        val source = context { encoded(backup("ru")).inputStream() }
        val request = assertNotNull(vm.requestExportDocument())
        vm.completeImportDocument(source, uri)
        assertNull(vm.requestImportDocument())
        vm.abandonDocumentRequest(request + 1)
        assertNull(vm.requestExportDocument())
        vm.completeExportDocument(source, null, general)
        assertIs<BackupUiState.Idle>(vm.uiState.value)
        assertNotNull(vm.requestImportDocument())
        vm.completeImportDocument(source, null)
        advanceUntilIdle()
        coVerify(exactly = 0) { manager.export(any()) }
        coVerify(exactly = 0) { manager.import(any(), any()) }
    }

    @Test
    fun `detached picker keeps its own reservation but a new host rejects its late result`() = runTest(dispatcher) {
        val vm = BackupViewModel(manager, dispatcher)
        val oldOwner = "old-host"
        val newOwner = "new-host"
        val retired = context { error("Retired document must not be read") }
        val current = backup("ru")
        assertNotNull(vm.requestImportDocument(oldOwner))
        vm.setDocumentHostAttached(oldOwner, false)
        assertNull(vm.requestImportDocument(oldOwner))
        assertNull(vm.requestExportDocument(oldOwner))
        assertNotNull(vm.requestImportDocument(newOwner))

        vm.completeImportDocument(retired, uri, oldOwner)
        advanceUntilIdle()
        assertIs<BackupUiState.Idle>(vm.uiState.value)
        assertNull(vm.preview.value)
        assertNull(vm.requestExportDocument(newOwner))
        vm.completeImportDocument(context { encoded(current).inputStream() }, uri, newOwner)
        advanceUntilIdle()
        vm.confirmPreview(assertNotNull(vm.preview.value).id, general)
        advanceUntilIdle()
        coVerify(exactly = 1) { manager.import(current, general) }
        assertIs<BackupUiState.ImportSuccess>(vm.uiState.value)
    }

    @Test
    fun `cancelled document read clears visible progress and permits a new import`() = runTest(dispatcher) {
        val vm = BackupViewModel(manager, dispatcher)
        val cancelled = context { throw CancellationException("provider cancelled") }
        vm.beginImport(cancelled, uri)
        advanceUntilIdle()
        assertIs<BackupUiState.Idle>(vm.uiState.value)
        assertNull(vm.preview.value)
        assertNull(vm.receipt.value)
        val next = backup("ja")
        vm.beginImport(context { encoded(next).inputStream() }, uri)
        advanceUntilIdle()
        vm.confirmPreview(assertNotNull(vm.preview.value).id, general)
        advanceUntilIdle()
        coVerify(exactly = 1) { manager.import(next, general) }
    }

    @Test
    fun `input close failure prevents restore and a fresh document can be imported`() = runTest(dispatcher) {
        val vm = BackupViewModel(manager, dispatcher)
        val data = backup("en")
        val input = object : FilterInputStream(encoded(data).inputStream()) {
            override fun close() {
                super.close()
                throw IOException("fixture input close failed")
            }
        }
        vm.beginImport(context { input }, uri)
        advanceUntilIdle()
        assertEquals("fixture input close failed", assertIs<BackupUiState.Error>(vm.uiState.value).message)
        assertNull(vm.preview.value)
        vm.confirmImport(general)
        coVerify(exactly = 0) { manager.import(any(), any()) }

        vm.dismissReceipt(assertNotNull(vm.receipt.value).id)
        vm.beginImport(context { encoded(data).inputStream() }, uri)
        advanceUntilIdle()
        vm.confirmPreview(assertNotNull(vm.preview.value).id, general)
        advanceUntilIdle()
        assertIs<BackupUiState.ImportSuccess>(vm.uiState.value)
        coVerify(exactly = 1) { manager.import(data, general) }
    }

    @Test
    fun `a stale document read failure cannot replace the next valid preview`() = runTest(dispatcher) {
        val vm = BackupViewModel(manager, dispatcher)
        val next = backup("en")
        val input = object : InputStream() {
            override fun read(): Int = error("The bounded reader uses the bulk read")
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                vm.beginImport(context { encoded(next).inputStream() }, uri)
                throw IOException("stale provider failure")
            }
        }
        vm.beginImport(context { input }, uri)
        advanceUntilIdle()
        assertEquals(BackupUiState.PendingImport(general), vm.uiState.value)
        assertNull(vm.receipt.value)
        vm.confirmPreview(assertNotNull(vm.preview.value).id, general)
        advanceUntilIdle()
        coVerify(exactly = 1) { manager.import(next, general) }
    }

    @Test
    fun `stale error acknowledgement cannot dismiss a replacement preview`() = runTest(dispatcher) {
        val vm = BackupViewModel(manager, dispatcher)
        vm.beginImport(context { "invalid archive".byteInputStream() }, uri)
        advanceUntilIdle()
        val failure = assertNotNull(vm.receipt.value)
        assertIs<BackupUiState.Error>(failure.state)
        val next = backup("ru")
        vm.beginImport(context { encoded(next).inputStream() }, uri)
        advanceUntilIdle()
        val preview = assertNotNull(vm.preview.value)
        vm.dismissReceipt(failure.id)
        assertEquals(preview, vm.preview.value)
        assertEquals(BackupUiState.PendingImport(general), vm.uiState.value)
        vm.confirmPreview(preview.id, general)
        advanceUntilIdle()
        coVerify(exactly = 1) { manager.import(next, general) }
    }

    @Test
    fun `provider close failure is reported and a new destination can be retried`() = runTest(dispatcher) {
        val vm = BackupViewModel(manager, dispatcher)
        val data = backup("en")
        coEvery { manager.export(general) } returns data
        val first = object : ByteArrayOutputStream() {
            override fun close() {
                throw IOException("fixture close failed")
            }
        }
        val retry = ByteArrayOutputStream()
        val resolver = mockk<ContentResolver>()
        every { resolver.openOutputStream(uri, "wt") } returnsMany listOf(first, retry)
        val destination = mockk<Context> { every { contentResolver } returns resolver }
        vm.export(destination, uri, general)
        advanceUntilIdle()
        assertEquals("fixture close failed", assertIs<BackupUiState.Error>(vm.uiState.value).message)
        assertTrue(first.size() > 0)
        vm.dismissReceipt(assertNotNull(vm.receipt.value).id)
        vm.export(destination, uri, general)
        advanceUntilIdle()
        assertIs<BackupUiState.ExportSuccess>(vm.uiState.value)
        assertEquals(data, AppBackupSerializer.deserializeAuto(retry.toByteArray()))
        coVerify(exactly = 2) { manager.export(general) }
    }

    @Test
    fun `cancelled picker result cannot start an import after its request generation changed`() = runTest(dispatcher) {
        val vm = BackupViewModel(manager, dispatcher)
        assertNotNull(vm.requestImportDocument())
        vm.cancelImport()
        vm.completeImportDocument(context { error("stale document must not be read") }, uri)
        advanceUntilIdle()
        assertIs<BackupUiState.Idle>(vm.uiState.value)
        assertNull(vm.preview.value)
        coVerify(exactly = 0) { manager.import(any(), any()) }

        val current = backup("en")
        assertNotNull(vm.requestImportDocument())
        vm.completeImportDocument(context { encoded(current).inputStream() }, uri)
        advanceUntilIdle()
        vm.confirmPreview(assertNotNull(vm.preview.value).id, general)
        advanceUntilIdle()
        coVerify(exactly = 1) { manager.import(current, general) }
        assertIs<BackupUiState.ImportSuccess>(vm.uiState.value)
    }

    @Test
    fun `two pending receipts block new documents even after the current preview is cancelled`() = runTest(dispatcher) {
        val vm = BackupViewModel(manager, dispatcher)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        coEvery { manager.export(general) } coAnswers {
            entered.complete(Unit)
            release.await()
            throw IOException("export unavailable")
        }
        val destination = mockk<Context>()
        val first = backup("fr")
        val second = backup("en")
        try {
            vm.export(destination, uri, general)
            runCurrent()
            assertTrue(entered.isCompleted)
            vm.beginImport(context { encoded(first).inputStream() }, uri)
            advanceUntilIdle()
            val firstPreview = assertNotNull(vm.preview.value)
            release.complete(Unit)
            advanceUntilIdle()
            val failedExport = assertNotNull(vm.receipt.value)
            assertEquals("export unavailable", assertIs<BackupUiState.Error>(failedExport.state).message)
            vm.confirmPreview(firstPreview.id, general)
            advanceUntilIdle()
            assertIs<BackupUiState.ImportSuccess>(vm.uiState.value)

            vm.beginImport(context { encoded(second).inputStream() }, uri)
            advanceUntilIdle()
            vm.cancelPreview(assertNotNull(vm.preview.value).id)
            assertIs<BackupUiState.Idle>(vm.uiState.value)
            assertTrue(vm.durableBlocked.value)
            assertNull(vm.requestImportDocument())
            assertNull(vm.requestExportDocument())
            vm.export(destination, uri, general)
            advanceUntilIdle()
            coVerify(exactly = 1) { manager.export(general) }
            coVerify(exactly = 1) { manager.import(first, general) }
            coVerify(exactly = 0) { manager.import(second, general) }

            vm.dismissReceipt(failedExport.id)
            assertFalse(vm.durableBlocked.value)
            assertNotNull(vm.requestImportDocument())
        } finally {
            release.complete(Unit)
            advanceUntilIdle()
        }
    }

    private fun context(openInput: () -> InputStream): Context {
        val resolver = mockk<ContentResolver>()
        every { resolver.openInputStream(uri) } answers { openInput() }
        return mockk { every { contentResolver } returns resolver }
    }

    private fun encoded(data: AppBackupData): ByteArray = AppBackupSerializer.serialize(data).toByteArray()

    private fun backup(locale: String) = AppBackupData(
        exportedAt = "2026-01-01T00:00:00Z",
        settings = BackupSettings(null, null, null, null, null, null, null, null, null, null, locale, null),
        urnetwork = BackupUrnetwork(),
        warpSlots = emptyList(),
        splitRules = emptyList(),
    )
}
