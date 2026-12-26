package ru.ozero.app.ui.backup

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import ru.ozero.corebackup.AppBackupData
import ru.ozero.corebackup.AppBackupManager
import ru.ozero.corebackup.AppBackupSerializer
import ru.ozero.corebackup.BackupCategory
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class BackupViewModelTest {

    private val dispatcher = StandardTestDispatcher()
    private lateinit var manager: AppBackupManager

    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        manager = mockk(relaxed = true)
        mockkObject(AppBackupSerializer)
    }

    @AfterEach
    fun tearDown() {
        Dispatchers.resetMain()
        unmockkObject(AppBackupSerializer)
    }

    @Test
    fun `export success writes encrypted payload and updates state`() = runTest(dispatcher) {
        val output = java.io.ByteArrayOutputStream()
        val context = contextWithOutput(output)
        val uri = backupUri()
        val data = sampleBackupData()

        coEvery { manager.export(setOf(BackupCategory.GENERAL_SETTINGS)) } returns data
        every { AppBackupSerializer.serializeEncrypted(data) } returns byteArrayOf(1, 2, 3, 4)

        val vm = BackupViewModel(manager, dispatcher)
        vm.export(context, uri, setOf(BackupCategory.GENERAL_SETTINGS))
        advanceUntilIdle()

        assertIs<BackupUiState.ExportSuccess>(vm.uiState.value)
        assertTrue(output.size() > 0)
        assertEquals(byteArrayOf(1, 2, 3, 4).toList(), output.toByteArray().toList())
        coVerify(exactly = 1) { manager.export(setOf(BackupCategory.GENERAL_SETTINGS)) }
    }

    @Test
    fun `replacing a longer document truncates it only after new backup encoding succeeds`(
        @TempDir directory: Path,
    ) = runTest(dispatcher) {
        val document = directory.resolve("existing.backup")
        val original = byteArrayOf(1, 2, 3, 4, 5)
        val replacement = byteArrayOf(8, 9)
        Files.write(document, original)
        val uri = backupUri()
        val resolver = mockk<ContentResolver>()
        val context = mockk<Context> { every { contentResolver } returns resolver }
        // A legitimate Android 14 provider can open at offset zero without truncating in default mode.
        every { resolver.openOutputStream(uri) } answers { Files.newOutputStream(document, StandardOpenOption.WRITE) }
        every { resolver.openOutputStream(uri, "wt") } answers {
            Files.newOutputStream(document, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)
        }
        val data = sampleBackupData()
        coEvery { manager.export(any()) } returns data
        every { AppBackupSerializer.serializeEncrypted(data) } throws IllegalArgumentException("Cannot encode")
        val vm = BackupViewModel(manager, dispatcher)
        vm.export(context, uri, BackupCategory.ALL)
        advanceUntilIdle()
        assertIs<BackupUiState.Error>(vm.uiState.value)
        assertEquals(original.toList(), Files.readAllBytes(document).toList())
        every { AppBackupSerializer.serializeEncrypted(data) } returns replacement
        vm.export(context, uri, BackupCategory.ALL)
        advanceUntilIdle()
        assertIs<BackupUiState.ExportSuccess>(vm.uiState.value)
        assertEquals(replacement.toList(), Files.readAllBytes(document).toList())
    }

    @Test
    fun `document provider and encode decode do not run on the UI dispatcher`() = runTest(dispatcher) {
        val uiThread = Thread.currentThread()
        val data = sampleBackupData()
        val resolver = mockk<ContentResolver>()
        val context = mockk<Context> { every { contentResolver } returns resolver }
        val uri = backupUri()
        val bytes = byteArrayOf(1, 2)
        val output = java.io.ByteArrayOutputStream()
        coEvery { manager.export(any()) } returns data
        every { resolver.openOutputStream(uri, "wt") } answers {
            check(Thread.currentThread() !== uiThread)
            output
        }
        every { resolver.openInputStream(uri) } answers {
            check(Thread.currentThread() !== uiThread)
            output.toByteArray().inputStream()
        }
        every { AppBackupSerializer.serializeEncrypted(data) } answers {
            check(Thread.currentThread() !== uiThread)
            bytes
        }
        every { AppBackupSerializer.deserializeAuto(bytes) } answers {
            check(Thread.currentThread() !== uiThread)
            data
        }

        val vm = BackupViewModel(manager)
        vm.export(context, uri, BackupCategory.ALL)
        assertIs<BackupUiState.ExportSuccess>(vm.uiState.first { it != BackupUiState.InProgress })
        assertEquals(bytes.toList(), output.toByteArray().toList())
        vm.beginImport(context, uri)
        assertIs<BackupUiState.PendingImport>(vm.uiState.first { it != BackupUiState.InProgress })
    }

    @Test
    fun `export failure surfaces error and leaves state readable`() = runTest(dispatcher) {
        val context = contextWithOutput(java.io.ByteArrayOutputStream())
        val uri = backupUri()

        coEvery { manager.export(any()) } throws IllegalStateException("boom")

        val vm = BackupViewModel(manager, dispatcher)
        vm.export(context, uri, BackupCategory.ALL)
        advanceUntilIdle()

        val state = assertIs<BackupUiState.Error>(vm.uiState.value)
        assertTrue(state.message.contains("boom"))
    }

    @Test
    fun `beginImport success sets pending import and confirmImport completes`() = runTest(dispatcher) {
        val context = contextWithInput(byteArrayOf(9, 8, 7))
        val data = sampleBackupData()

        every { AppBackupSerializer.deserializeAuto(byteArrayOf(9, 8, 7)) } returns data

        val vm = BackupViewModel(manager, dispatcher)
        vm.beginImport(context, backupUri())
        advanceUntilIdle()

        val pending = assertIs<BackupUiState.PendingImport>(vm.uiState.value)
        assertTrue(pending.availableCategories.isNotEmpty())

        coEvery { manager.import(data, any()) } returns Unit

        vm.confirmImport(setOf(BackupCategory.GENERAL_SETTINGS))
        advanceUntilIdle()

        assertIs<BackupUiState.ImportSuccess>(vm.uiState.value)

        vm.confirmImport(setOf(BackupCategory.GENERAL_SETTINGS))
        advanceUntilIdle()

        coVerify(exactly = 1) { manager.import(data, any()) }
    }

    @Test
    fun `incompatible routing blocks selected restore but other categories remain recoverable`() = runTest(dispatcher) {
        val original = sampleBackupData()
        val data = original.copy(settings = original.settings.copy(routingConfigJson = "{invalid"))
        every { AppBackupSerializer.deserializeAuto(any()) } returns data
        val vm = BackupViewModel(manager, dispatcher)
        val context = contextWithInput(byteArrayOf(1))
        val uri = backupUri()
        vm.beginImport(context, uri)
        advanceUntilIdle()
        vm.confirmImport(setOf(BackupCategory.SPLIT_TUNNEL))
        advanceUntilIdle()
        assertIs<BackupUiState.Error>(vm.uiState.value)
        coVerify(exactly = 0) { manager.import(any(), any()) }
        vm.dismissResult()
        vm.beginImport(contextWithInput(byteArrayOf(1)), uri)
        advanceUntilIdle()
        val selected = setOf(BackupCategory.GENERAL_SETTINGS)
        vm.confirmImport(selected)
        advanceUntilIdle()
        assertIs<BackupUiState.ImportSuccess>(vm.uiState.value)
        coVerify(exactly = 1) { manager.import(data, selected) }
    }

    @Test
    fun `beginImport replaces previous pending backup with latest parsed data`() = runTest(dispatcher) {
        val first = sampleBackupData().copy(exportedAt = "2026-06-07T00:00:00Z")
        val second = sampleBackupData().copy(exportedAt = "2026-06-08T00:00:00Z")
        val contextA = contextWithInput(byteArrayOf(1))
        val contextB = contextWithInput(byteArrayOf(2))

        every { AppBackupSerializer.deserializeAuto(byteArrayOf(1)) } returns first
        every { AppBackupSerializer.deserializeAuto(byteArrayOf(2)) } returns second
        coEvery { manager.import(second, any()) } returns Unit

        val vm = BackupViewModel(manager, dispatcher)
        vm.beginImport(contextA, backupUri())
        advanceUntilIdle()
        vm.beginImport(contextB, backupUri())
        advanceUntilIdle()

        vm.confirmImport(setOf(BackupCategory.GENERAL_SETTINGS))
        advanceUntilIdle()

        assertIs<BackupUiState.ImportSuccess>(vm.uiState.value)
        coVerify(exactly = 0) { manager.import(first, any()) }
        coVerify(exactly = 1) { manager.import(second, setOf(BackupCategory.GENERAL_SETTINGS)) }
    }

    @Test
    fun `beginImport failure sets error and cancelImport resets to idle`() = runTest(dispatcher) {
        val context = contextWithInput(byteArrayOf(1))
        every { AppBackupSerializer.deserializeAuto(byteArrayOf(1)) } throws IllegalArgumentException("bad")

        val vm = BackupViewModel(manager, dispatcher)
        vm.beginImport(context, backupUri())
        advanceUntilIdle()

        val error = assertIs<BackupUiState.Error>(vm.uiState.value)
        assertTrue(error.message.contains("bad"))

        vm.cancelImport()
        assertIs<BackupUiState.Idle>(vm.uiState.value)

        vm.dismissResult()
        assertIs<BackupUiState.Idle>(vm.uiState.value)
    }

    @Test
    fun `late picker cancellation cannot abandon a newer request`() = runTest(dispatcher) {
        val vm = BackupViewModel(manager, dispatcher)
        val old = requireNotNull(vm.requestImportDocument())
        vm.abandonDocumentRequest(old)
        val current = requireNotNull(vm.requestExportDocument())
        vm.abandonDocumentRequest(old)
        assertEquals(null, vm.requestImportDocument())
        vm.abandonDocumentRequest(current)
        vm.abandonDocumentRequest(current)
        assertTrue(requireNotNull(vm.requestImportDocument()) > current)
    }

    @Test
    fun `confirmImport without pending data does nothing`() = runTest(dispatcher) {
        val vm = BackupViewModel(manager, dispatcher)
        vm.confirmImport(setOf(BackupCategory.GENERAL_SETTINGS))
        advanceUntilIdle()

        assertIs<BackupUiState.Idle>(vm.uiState.value)
        coVerify(exactly = 0) { manager.import(any(), any()) }
    }

    @Test
    fun `cancelImport clears pending data so confirmImport cannot import stale backup`() = runTest(dispatcher) {
        val context = contextWithInput(byteArrayOf(9, 8, 7))
        val data = sampleBackupData()

        every { AppBackupSerializer.deserializeAuto(byteArrayOf(9, 8, 7)) } returns data

        val vm = BackupViewModel(manager, dispatcher)
        vm.beginImport(context, backupUri())
        advanceUntilIdle()
        assertIs<BackupUiState.PendingImport>(vm.uiState.value)

        vm.cancelImport()
        vm.confirmImport(setOf(BackupCategory.GENERAL_SETTINGS))
        advanceUntilIdle()

        assertIs<BackupUiState.Idle>(vm.uiState.value)
        coVerify(exactly = 0) { manager.import(any(), any()) }
    }

    @Test
    fun `export failure when output stream missing surfaces unknown error`() = runTest(dispatcher) {
        val data = sampleBackupData()
        coEvery { manager.export(BackupCategory.ALL) } returns data
        every { AppBackupSerializer.serializeEncrypted(data) } returns byteArrayOf(4, 2)
        val resolver = mockk<ContentResolver>()
        every { resolver.openOutputStream(any(), "wt") } returns null
        val context = mockk<Context> {
            every { contentResolver } returns resolver
        }

        val vm = BackupViewModel(manager, dispatcher)
        vm.export(context, backupUri(), BackupCategory.ALL)
        advanceUntilIdle()

        val state = assertIs<BackupUiState.Error>(vm.uiState.value)
        assertTrue(state.message.contains("Cannot open output stream"))
        verify(exactly = 1) { resolver.openOutputStream(any(), "wt") }
    }

    @Test
    fun `export failure while writing stream surfaces error instead of success`() = runTest(dispatcher) {
        val context = contextWithOutput(
            object : java.io.OutputStream() {
                override fun write(b: Int) {
                    throw java.io.IOException("disk full")
                }
            },
        )
        val data = sampleBackupData()

        coEvery { manager.export(BackupCategory.ALL) } returns data
        every { AppBackupSerializer.serializeEncrypted(data) } returns byteArrayOf(1, 2, 3)

        val vm = BackupViewModel(manager, dispatcher)
        vm.export(context, backupUri(), BackupCategory.ALL)
        advanceUntilIdle()

        val state = assertIs<BackupUiState.Error>(vm.uiState.value)
        assertTrue(state.message.contains("disk full"))
        coVerify(exactly = 1) { manager.export(BackupCategory.ALL) }
    }

    @Test
    fun `beginImport failure when input stream missing surfaces unknown error`() = runTest(dispatcher) {
        val resolver = mockk<ContentResolver>()
        every { resolver.openInputStream(any()) } returns null
        val context = mockk<Context> {
            every { contentResolver } returns resolver
        }

        val vm = BackupViewModel(manager, dispatcher)
        vm.beginImport(context, backupUri())
        advanceUntilIdle()

        val state = assertIs<BackupUiState.Error>(vm.uiState.value)
        assertTrue(state.message.contains("Cannot open input stream"))
    }

    @Test
    fun `beginImport rejects oversized payload before deserializing`() = runTest(dispatcher) {
        val context = contextWithInputStream(SizedInputStream(BackupViewModel.MAX_IMPORT_BYTES + 1))

        val vm = BackupViewModel(manager, dispatcher)
        vm.beginImport(context, backupUri())
        advanceUntilIdle()

        val state = assertIs<BackupUiState.Error>(vm.uiState.value)
        assertTrue(state.message.contains("larger"))
        verify(exactly = 0) { AppBackupSerializer.deserializeAuto(any()) }
    }

    @Test
    fun `confirmImport failure clears pending and exposes error`() = runTest(dispatcher) {
        val context = contextWithInput(byteArrayOf(9, 8, 7))
        val data = sampleBackupData()

        every { AppBackupSerializer.deserializeAuto(byteArrayOf(9, 8, 7)) } returns data
        coEvery { manager.import(data, any()) } throws IllegalStateException("import boom")

        val vm = BackupViewModel(manager, dispatcher)
        vm.beginImport(context, backupUri())
        advanceUntilIdle()

        vm.confirmImport(setOf(BackupCategory.GENERAL_SETTINGS))
        advanceUntilIdle()

        val state = assertIs<BackupUiState.Error>(vm.uiState.value)
        assertTrue(state.message.contains("import boom"))

        vm.confirmImport(setOf(BackupCategory.GENERAL_SETTINGS))
        advanceUntilIdle()

        coVerify(exactly = 1) { manager.import(data, any()) }
        vm.cancelImport()
        assertIs<BackupUiState.Error>(vm.uiState.value)
        vm.dismissResult()
        assertIs<BackupUiState.Idle>(vm.uiState.value)
    }

    @Test
    fun `dismissResult resets error and success states to idle`() = runTest(dispatcher) {
        val context = contextWithOutput(java.io.ByteArrayOutputStream())
        val uri = backupUri()

        coEvery { manager.export(any()) } throws IllegalStateException("boom")

        val vm = BackupViewModel(manager, dispatcher)
        vm.export(context, uri, BackupCategory.ALL)
        advanceUntilIdle()
        assertIs<BackupUiState.Error>(vm.uiState.value)

        vm.dismissResult()
        assertIs<BackupUiState.Idle>(vm.uiState.value)
    }

    private fun contextWithOutput(output: java.io.OutputStream): Context {
        val resolver = mockk<ContentResolver>()
        every { resolver.openOutputStream(any(), "wt") } returns output
        return mockk {
            every { contentResolver } returns resolver
        }
    }

    private fun backupUri(): Uri = mockk(relaxed = true)

    private fun contextWithInput(bytes: ByteArray): Context {
        return contextWithInputStream(bytes.inputStream())
    }

    private fun contextWithInputStream(input: InputStream): Context {
        val resolver = mockk<ContentResolver>()
        every { resolver.openInputStream(any()) } returns input
        return mockk {
            every { contentResolver } returns resolver
        }
    }

    private class SizedInputStream(size: Int) : InputStream() {
        private var remaining = size

        override fun read(): Int {
            if (remaining <= 0) return -1
            remaining--
            return 0
        }

        override fun read(buffer: ByteArray, off: Int, len: Int): Int {
            if (remaining <= 0) return -1
            val read = minOf(len, remaining)
            buffer.fill(0, off, off + read)
            remaining -= read
            return read
        }
    }

    private fun sampleBackupData(): AppBackupData = AppBackupData(
        exportedAt = "2026-06-07T00:00:00Z",
        settings = ru.ozero.corebackup.BackupSettings(
            splitMode = "auto",
            ipv6Enabled = true,
            autoStart = false,
            manualEngine = "warp",
            bydpiWinningArgs = "--ok",
            urnetworkEnabled = true,
            urnetworkJwt = "jwt",
            customDnsServers = "1.1.1.1",
            hostsMode = "block",
            hostsList = "a.example",
            uiLocaleTag = "ru",
            appMode = "vpn",
            engineAutoPriority = "true",
            trafficMode = "tunnel",
            bydpiUseUiMode = true,
            bydpiUiSettingsJson = "{}",
            bydpiDefaultAccepted = true,
            urnetworkCountryCode = "NL",
            fptnToken = "token",
        ),
        urnetwork = ru.ozero.corebackup.BackupUrnetwork(byJwt = "jwta"),
        warpSlots = emptyList(),
        splitRules = emptyList(),
    )
}
