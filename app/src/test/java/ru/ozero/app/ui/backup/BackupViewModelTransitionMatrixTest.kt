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
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import ru.ozero.corebackup.AppBackupData
import ru.ozero.corebackup.AppBackupManager
import ru.ozero.corebackup.AppBackupSerializer
import ru.ozero.corebackup.BackupCategory
import ru.ozero.corebackup.BackupSettings
import ru.ozero.corebackup.BackupUrnetwork
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.stream.Stream
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Parameterized public-action coverage for backup import/export state transitions. */
class BackupViewModelTransitionMatrixTest {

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

    @ParameterizedTest(name = "export: {0}")
    @MethodSource("exportCases")
    fun `export maps success and failures to terminal UI state`(case: ExportCase) = runTest(dispatcher) {
        val payload = backupData()
        val output = case.outputFactory()
        val context = contextWithOutput(output)
        if (case.managerFailure != null) {
            coEvery { manager.export(case.categories) } throws case.managerFailure
        } else {
            coEvery { manager.export(case.categories) } returns payload
        }
        if (case.serializerFailure != null) {
            every { AppBackupSerializer.serializeEncrypted(payload) } throws case.serializerFailure
        } else {
            every { AppBackupSerializer.serializeEncrypted(payload) } returns case.bytes
        }

        val vm = BackupViewModel(manager, dispatcher)
        vm.export(context, uri(), case.categories)
        advanceUntilIdle()

        if (case.expectedError == null) {
            assertIs<BackupUiState.ExportSuccess>(vm.uiState.value, case.name)
        } else {
            val error = assertIs<BackupUiState.Error>(vm.uiState.value, case.name)
            assertTrue(error.message.contains(case.expectedError), "${case.name}: ${error.message}")
        }
        if (case.managerFailure == null) {
            coVerify(exactly = 1) { manager.export(case.categories) }
        } else {
            coVerify(exactly = 1) { manager.export(case.categories) }
            verify(exactly = 0) { AppBackupSerializer.serializeEncrypted(any()) }
        }
        if (case.expectedError == null) {
            assertEquals(case.bytes.toList(), (output as ByteArrayOutputStream).toByteArray().toList())
        }
    }

    @ParameterizedTest(name = "import parse: {0}")
    @MethodSource("importParseCases")
    fun `beginImport maps readable payloads and parser failures`(case: ImportParseCase) = runTest(dispatcher) {
        val context = case.inputFactory?.invoke()?.let(::contextWithInput) ?: contextWithMissingInput()
        if (case.parserFailure != null) {
            every { AppBackupSerializer.deserializeAuto(any()) } throws case.parserFailure
        } else if (case.parseResult != null) {
            every { AppBackupSerializer.deserializeAuto(any()) } returns case.parseResult
        }

        val vm = BackupViewModel(manager, dispatcher)
        vm.beginImport(context, uri())
        advanceUntilIdle()

        if (case.expectedError != null) {
            val error = assertIs<BackupUiState.Error>(vm.uiState.value, case.name)
            assertTrue(error.message.contains(case.expectedError), "${case.name}: ${error.message}")
        } else {
            val pending = assertIs<BackupUiState.PendingImport>(vm.uiState.value, case.name)
            assertEquals(case.expectedCategories, pending.availableCategories, case.name)
        }
        if (case.shouldParse) {
            verify(exactly = 1) { AppBackupSerializer.deserializeAuto(case.bytes) }
        } else {
            verify(exactly = 0) { AppBackupSerializer.deserializeAuto(any()) }
        }
        coVerify(exactly = 0) { manager.import(any(), any()) }
    }

    @ParameterizedTest(name = "confirm import: {0}")
    @MethodSource("confirmCases")
    fun `confirmImport consumes pending data for each category selection and failure outcome`(
        case: ConfirmCase,
    ) = runTest(dispatcher) {
        val payloadBytes = byteArrayOf(4, 5, 6)
        val payload = backupData()
        every { AppBackupSerializer.deserializeAuto(payloadBytes) } returns payload
        coEvery { manager.import(payload, case.categories) } answers {
            case.failure?.let { throw it }
            Unit
        }
        val vm = BackupViewModel(manager, dispatcher)
        vm.beginImport(contextWithInput(ByteArrayInputStream(payloadBytes)), uri())
        advanceUntilIdle()
        assertIs<BackupUiState.PendingImport>(vm.uiState.value)

        vm.confirmImport(case.categories)
        advanceUntilIdle()

        if (case.failure == null) {
            assertIs<BackupUiState.ImportSuccess>(vm.uiState.value, case.name)
        } else {
            val error = assertIs<BackupUiState.Error>(vm.uiState.value, case.name)
            assertTrue(error.message.contains(case.expectedError!!), case.name)
        }
        vm.confirmImport(case.categories)
        advanceUntilIdle()
        coVerify(exactly = 1) { manager.import(payload, case.categories) }
    }

    @ParameterizedTest(name = "pending import cancel: {0}")
    @MethodSource("cancelCases")
    fun `cancelImport prevents later confirmation of abandoned payload`(case: CancelCase) = runTest(dispatcher) {
        val payloadBytes = byteArrayOf(7)
        val payload = backupData()
        every { AppBackupSerializer.deserializeAuto(payloadBytes) } returns payload
        val vm = BackupViewModel(manager, dispatcher)
        if (case.hasPending) {
            vm.beginImport(contextWithInput(ByteArrayInputStream(payloadBytes)), uri())
            advanceUntilIdle()
            assertIs<BackupUiState.PendingImport>(vm.uiState.value)
        }

        vm.cancelImport()
        vm.confirmImport(BackupCategory.ALL)
        advanceUntilIdle()

        assertIs<BackupUiState.Idle>(vm.uiState.value, case.name)
        coVerify(exactly = 0) { manager.import(any(), any()) }
    }

    data class ExportCase(
        val name: String,
        val categories: Set<BackupCategory>,
        val bytes: ByteArray,
        val managerFailure: Throwable? = null,
        val serializerFailure: Throwable? = null,
        val expectedError: String? = null,
        val outputFactory: () -> OutputStream = { ByteArrayOutputStream() },
    )

    data class ImportParseCase(
        val name: String,
        val bytes: ByteArray,
        val inputFactory: (() -> InputStream)?,
        val parseResult: AppBackupData? = null,
        val parserFailure: Throwable? = null,
        val expectedCategories: Set<BackupCategory> = emptySet(),
        val expectedError: String? = null,
        val shouldParse: Boolean = true,
    )

    data class ConfirmCase(
        val name: String,
        val categories: Set<BackupCategory>,
        val failure: Throwable? = null,
        val expectedError: String? = null,
    )

    data class CancelCase(val name: String, val hasPending: Boolean)

    companion object {
        @JvmStatic
        fun exportCases(): Stream<ExportCase> {
            val selected = setOf(BackupCategory.GENERAL_SETTINGS)
            return Stream.of(
                ExportCase("empty category set still serializes", emptySet(), byteArrayOf(1, 2)),
                ExportCase("single category payload", selected, byteArrayOf(3)),
                ExportCase("all categories payload", BackupCategory.ALL, byteArrayOf(0, 1, 2)),
                ExportCase(
                    "manager exception", selected, byteArrayOf(), IllegalStateException("export failed"),
                    expectedError = "export failed",
                ),
                ExportCase(
                    "manager exception without message", selected, byteArrayOf(), Throwable(),
                    expectedError = "Unknown error",
                ),
                ExportCase(
                    "serializer exception", selected, byteArrayOf(),
                    serializerFailure = IllegalArgumentException("cannot encode"), expectedError = "cannot encode",
                ),
                ExportCase(
                    "serializer exception without message", selected, byteArrayOf(),
                    serializerFailure = IOException(), expectedError = "Unknown error",
                ),
                ExportCase(
                    "missing output stream",
                    selected,
                    byteArrayOf(1),
                    expectedError = "Cannot open output stream",
                    outputFactory = { MissingOutputStream },
                ),
                ExportCase(
                    "write failure",
                    selected,
                    byteArrayOf(1),
                    expectedError = "disk full",
                    outputFactory = {
                        object : OutputStream() {
                            override fun write(b: Int) {
                                throw IOException("disk full")
                            }
                        }
                    },
                ),
                ExportCase(
                    "close failure",
                    selected,
                    byteArrayOf(1),
                    expectedError = "close failed",
                    outputFactory = {
                        object : OutputStream() {
                            override fun write(b: Int) = Unit
                            override fun close() {
                                throw IOException("close failed")
                            }
                        }
                    },
                ),
            )
        }

        @JvmStatic
        fun importParseCases(): Stream<ImportParseCase> {
            val bytes = byteArrayOf(9, 8)
            val generalOnly = BackupSettings(
                splitMode = null, ipv6Enabled = true, autoStart = null, manualEngine = null,
                bydpiWinningArgs = null, urnetworkEnabled = null, urnetworkJwt = null,
                customDnsServers = null, hostsMode = null, hostsList = null,
                uiLocaleTag = null, appMode = null,
            )
            val generalData = backupData().copy(settings = generalOnly)
            val emptyData = backupData().copy(
                settings = generalOnly.copy(ipv6Enabled = null),
                urnetwork = BackupUrnetwork(),
                warpSlots = emptyList(),
                splitRules = emptyList(),
            )
            return Stream.of(
                ImportParseCase("empty payload can be parsed", byteArrayOf(), {
                    ByteArrayInputStream(byteArrayOf())
                }, emptyData, expectedCategories = emptySet()),
                ImportParseCase("single available category", bytes, {
                    ByteArrayInputStream(bytes)
                }, generalData, expectedCategories = setOf(BackupCategory.GENERAL_SETTINGS, BackupCategory.URNETWORK)),
                ImportParseCase("corrupt format", bytes, {
                    ByteArrayInputStream(bytes)
                }, parserFailure = IllegalArgumentException("invalid backup"), expectedError = "invalid backup"),
                ImportParseCase("parser failure without message", bytes, {
                    ByteArrayInputStream(bytes)
                }, parserFailure = IOException(), expectedError = "Unknown error"),
                ImportParseCase(
                    "missing input stream",
                    bytes,
                    null,
                    expectedError = "Cannot open input stream",
                    shouldParse = false,
                ),
                ImportParseCase("input read failure", bytes, {
                    object : InputStream() {
                        override fun read(): Int = throw IOException("read failed")
                    }
                }, expectedError = "read failed", shouldParse = false),
                ImportParseCase("payload one byte over limit", byteArrayOf(), {
                    SizedInputStream(
                        BackupViewModel.MAX_IMPORT_BYTES + 1
                    )
                }, expectedError = "larger", shouldParse = false),
                ImportParseCase(
                    "payload exactly at limit reaches parser",
                    ByteArray(BackupViewModel.MAX_IMPORT_BYTES),
                    { SizedInputStream(BackupViewModel.MAX_IMPORT_BYTES) },
                    parserFailure = IOException("boundary payload rejected by parser"),
                    expectedError = "boundary payload rejected by parser",
                ),
            )
        }

        @JvmStatic
        fun confirmCases(): Stream<ConfirmCase> = Stream.of(
            ConfirmCase("empty selection", emptySet()),
            ConfirmCase("one category", setOf(BackupCategory.WARP)),
            ConfirmCase("all categories", BackupCategory.ALL),
            ConfirmCase(
                "manager failure", setOf(BackupCategory.GENERAL_SETTINGS),
                IllegalStateException("restore failed"), "restore failed",
            ),
            ConfirmCase("manager failure without message", BackupCategory.ALL, IOException(), "Unknown error"),
        )

        @JvmStatic
        fun cancelCases(): Stream<CancelCase> = Stream.of(
            CancelCase("cancel while idle", false),
            CancelCase("cancel pending confirmation", true),
        )

        private fun backupData() = AppBackupData(
            exportedAt = "2026-06-07T00:00:00Z",
            settings = BackupSettings(
                splitMode = "auto", ipv6Enabled = true, autoStart = false, manualEngine = "warp",
                bydpiWinningArgs = "--ok", urnetworkEnabled = true, urnetworkJwt = "jwt",
                customDnsServers = "1.1.1.1", hostsMode = "block", hostsList = "a.example",
                uiLocaleTag = "ru", appMode = "vpn",
            ),
            urnetwork = BackupUrnetwork(byJwt = "jwt"),
            warpSlots = emptyList(),
            splitRules = emptyList(),
        )
    }

    private object MissingOutputStream : OutputStream() {
        override fun write(b: Int) = Unit
    }

    private fun contextWithOutput(output: OutputStream): Context {
        val resolver = mockk<ContentResolver>()
        every { resolver.openOutputStream(any(), "wt") } returns if (output === MissingOutputStream) null else output
        return mockk { every { contentResolver } returns resolver }
    }

    private fun contextWithInput(input: InputStream): Context {
        val resolver = mockk<ContentResolver>()
        every { resolver.openInputStream(any()) } returns input
        return mockk { every { contentResolver } returns resolver }
    }

    private fun contextWithMissingInput(): Context {
        val resolver = mockk<ContentResolver>()
        every { resolver.openInputStream(any()) } returns null
        return mockk { every { contentResolver } returns resolver }
    }

    private fun uri(): Uri = mockk(relaxed = true)

    private class SizedInputStream(size: Int) : InputStream() {
        private var remaining = size
        override fun read(): Int {
            if (remaining == 0) return -1
            remaining--
            return 0
        }
        override fun read(buffer: ByteArray, off: Int, len: Int): Int {
            if (remaining == 0) return -1
            val count = minOf(len, remaining)
            buffer.fill(0, off, off + count)
            remaining -= count
            return count
        }
    }
}
