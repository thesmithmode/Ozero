package ru.ozero.app.ui.logs

import android.content.Context
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.app.logging.LogFileStore
import ru.ozero.app.logging.LogBuffer
import ru.ozero.app.logging.LogEntry
import ru.ozero.app.logging.LogLevel
import ru.ozero.app.logging.LogcatReader
import ru.ozero.app.logging.UnifiedLogger
import ru.ozero.enginescore.RouteLogEvent
import ru.ozero.enginescore.RouteNetwork
import ru.ozero.enginescore.RoutePath
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class LogsViewModelTest {

    private val dispatcher = StandardTestDispatcher()
    private lateinit var buffer: LogBuffer
    private lateinit var reader: LogcatReader
    private lateinit var vm: LogsViewModel

    @TempDir
    lateinit var tempDir: File

    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        LogFileStore.resetForTest()
        buffer = LogBuffer()
        reader = LogcatReader(buffer)
        vm = LogsViewModel(buffer, reader).also { it.ioContext = dispatcher }
    }

    @AfterEach
    fun tearDown() {
        vm.closeForTest()
        LogFileStore.resetForTest()
        Dispatchers.resetMain()
        reader.shutdown()
    }

    @Test
    fun `initial refresh = 0`() {
        assertEquals(0L, vm.refresh.value)
    }

    @Test
    fun `clear() обновляет refresh timestamp до большего значения`() = runTest(dispatcher) {
        val before = vm.refresh.value
        vm.clear()
        runCurrent()
        assertTrue(
            vm.refresh.value > before,
            "clear() обязан увеличивать refresh — UI наблюдает StateFlow для триггера re-poll, " +
                "без обновления tab Logs не покажет очищенное состояние",
        )
    }

    @Test
    fun `clear() очищает LogBuffer`() = runTest(dispatcher) {
        buffer.append(
            ru.ozero.app.logging.LogEntry(
                timestampMs = 0L,
                level = ru.ozero.app.logging.LogLevel.INFO,
                tag = "T",
                pid = 0,
                message = "test",
            ),
        )
        assertEquals(1, buffer.size())
        vm.clear()
        runCurrent()
        assertEquals(
            0,
            buffer.size(),
            "clear() обязан очистить in-memory ring buffer — иначе старые logs остаются после Clear",
        )
    }

    @Test
    fun `copyAll() возвращает строку (UnifiedLogger без init = empty)`() {
        val result = vm.copyAll()
        assertEquals(
            "",
            result,
            "Без UnifiedLogger.init() targetRef=null → read() возвращает '' — " +
                "тест в isolation проверяет что copyAll не падает на null target",
        )
    }

    @Test
    fun `sanitizeClipboardLogText redacts sensitive clipboard payload`() {
        val raw = listOf(
            "token=abcdefghijklmnopqrstuvwxyzABCDEF0123456789",
            "vless://secret@example.com/path",
            "socks5://user:pass@proxy.example.com",
        ).joinToString(" ")

        val result = sanitizeClipboardLogText(raw)

        assertTrue(result.contains("token=<redacted-token>"))
        assertTrue(result.contains("<redacted-uri>"))
        assertTrue(result.contains("socks5://<redacted>@proxy.example.com"))
        assertTrue(!result.contains("abcdefghijklmnopqrstuvwxyzABCDEF0123456789"))
        assertTrue(!result.contains("vless://secret@example.com/path"))
        assertTrue(!result.contains("user:pass"))
    }

    @Test
    fun `clipboard sanitization preserves separate lines and complete long journals`() {
        val source = (1..100).joinToString("\n", postfix = "\n") { "entry-$it password=example" }
        val result = sanitizeClipboardLogText(source)
        assertEquals(100, result.lineSequence().count { it.isNotEmpty() })
        assertTrue(result.contains("entry-100 password=<redacted-token>"))
        assertTrue(result.endsWith("\n"))
    }

    @Test
    fun `LogsUiState builds sorted available tags with all first`() {
        val state = LogsUiState(
            entries = listOf(
                entry(tag = "Z"),
                entry(tag = "A"),
                entry(tag = "Z"),
            )
        )

        assertEquals(listOf(FILTER_ALL, "A", "Z"), state.availableTags)
    }

    @Test
    fun `LogsUiState filters by tag`() {
        val state = LogsUiState(
            entries = listOf(entry(tag = "A"), entry(tag = "B")),
            tagFilter = "B",
        )

        assertEquals(listOf("B"), state.filteredEntries.map { it.tag })
    }

    @Test
    fun `LogsUiState filters by minimum level severity`() {
        val state = LogsUiState(
            entries = listOf(
                entry(level = LogLevel.INFO),
                entry(level = LogLevel.WARN),
                entry(level = LogLevel.ERROR),
            ),
            levelFilter = LogLevel.WARN.name,
        )

        assertEquals(listOf(LogLevel.WARN, LogLevel.ERROR), state.filteredEntries.map { it.level })
    }

    @Test
    fun `LogsUiState unknown level does not hide entries`() {
        val state = LogsUiState(
            entries = listOf(entry(level = LogLevel.DEBUG), entry(level = LogLevel.ERROR)),
            levelFilter = "UNKNOWN",
        )

        assertEquals(2, state.filteredEntries.size)
    }

    @Test
    fun `LogsUiState filter all keeps all entries`() {
        val state = LogsUiState(
            entries = listOf(entry(tag = "A"), entry(tag = "B")),
        )

        assertEquals(2, state.filteredEntries.size)
    }

    @Test
    fun `logEntryLazyKey stays unique for repeated log lines`() {
        val repeated = LogEntry(
            timestampMs = 1_781_960_220_000L,
            level = LogLevel.WARN,
            tag = "SingboxRoutedProbe",
            pid = 0,
            message = "routed probe failed: SSLHandshakeException",
        )

        assertTrue(logEntryLazyKey(0, repeated) != logEntryLazyKey(1, repeated))
    }

    @Test
    fun `onTagFilter updates ui state tag filter`() = runTest(dispatcher) {
        val job = backgroundScope.launch(dispatcher) { vm.uiState.collect { } }

        try {
            runCurrent()
            vm.onTagFilter("App")
            runCurrent()

            assertEquals("App", vm.uiState.value.tagFilter)
            assertEquals(FILTER_ALL, vm.uiState.value.levelFilter)
        } finally {
            job.cancel()
        }
    }

    @Test
    fun `onLevelFilter updates ui state level filter`() = runTest(dispatcher) {
        val job = backgroundScope.launch(dispatcher) { vm.uiState.collect { } }

        try {
            runCurrent()
            vm.onLevelFilter(LogLevel.ERROR.name)
            runCurrent()

            assertEquals(LogLevel.ERROR.name, vm.uiState.value.levelFilter)
            assertEquals(FILTER_ALL, vm.uiState.value.tagFilter)
        } finally {
            job.cancel()
        }
    }

    @Test
    fun `copyFiltered returns entries at or above selected level`() {
        initUnifiedLogger()
        UnifiedLogger.writeRawSync(logLine("INFO", "App", "visible info"))
        UnifiedLogger.writeRawSync(logLine("WARN", "App", "visible warn"))
        UnifiedLogger.writeRawSync(logLine("ERROR", "App", "visible error"))

        val result = vm.copyFiltered(LogLevel.WARN)

        assertTrue(!result.contains("visible info"))
        assertTrue(result.contains("visible warn"))
        assertTrue(result.contains("visible error"))
    }

    @Test
    fun `copyFiltered returns empty string when nothing matches`() {
        initUnifiedLogger()
        UnifiedLogger.writeRawSync(logLine("INFO", "App", "info only"))

        val result = vm.copyFiltered(LogLevel.ERROR)

        assertEquals("", result)
    }

    @Test
    fun `copy and share include typed route events at their info severity`() = runTest(dispatcher) {
        initUnifiedLogger()
        val events = listOf(
            RouteLogEvent(1, RouteNetwork.TCP, RoutePath.DIRECT, 0),
            RouteLogEvent(2, RouteNetwork.UDP, RoutePath.PROXY, 1),
        )
        val all = vm.copyAll(events)
        assertTrue(all.contains("#1 TCP DIRECT"))
        assertTrue(all.indexOf("#1 TCP DIRECT") < all.indexOf("#2 UDP PROXY"))
        assertEquals(all, vm.copyFiltered(LogLevel.INFO, events))
        assertEquals("", vm.copyFiltered(LogLevel.WARN, events))
        var ready: File? = null
        vm.createFilteredFile(LogLevel.INFO, events) { ready = it }
        runCurrent()
        assertEquals(all, assertNotNull(ready).readText())
        assertTrue(!all.contains("secret.example"))
    }

    @Test
    fun `createFilteredFile writes filtered log file when matching entries exist`() = runTest(dispatcher) {
        initUnifiedLogger()
        UnifiedLogger.writeRawSync(logLine("DEBUG", "App", "debug line"))
        UnifiedLogger.writeRawSync(logLine("ERROR", "App", "error line"))
        var ready: File? = null

        vm.createFilteredFile(LogLevel.ERROR) { ready = it }
        runCurrent()

        val out = assertNotNull(ready)
        assertEquals("ozero_error.log", out.name)
        assertTrue(out.readText().contains("error line"))
        assertTrue(!out.readText().contains("debug line"))
    }

    @Test
    fun exportReportsFailureWithoutReplacingAnExistingDirectory() = runTest(dispatcher) {
        initUnifiedLogger()
        UnifiedLogger.writeRawSync(logLine("ERROR", "App", "error line"))
        val blocked = File(assertNotNull(UnifiedLogger.file()).parentFile, "ozero_error.log")
        assertTrue(blocked.mkdir())
        var result: File? = blocked

        vm.createFilteredFile(LogLevel.ERROR) { result = it }
        runCurrent()

        assertNull(result)
        assertTrue(blocked.isDirectory)
    }

    @Test
    fun `clipboard preserves an unterminated file and separates the first route event`() {
        initUnifiedLogger()
        val file = requireNotNull(UnifiedLogger.file())
        val finalLine = logLine("WARN", "App", "last written entry")
        val events = listOf(RouteLogEvent(8, RouteNetwork.UDP, RoutePath.DIRECT, 2))
        file.writeText(finalLine)
        assertEquals(finalLine, vm.copyAll())
        val joined = vm.copyAll(events)
        assertEquals(2, joined.lineSequence().filter(String::isNotEmpty).count())
        assertEquals(finalLine, joined.substringBefore('\n'))
        assertTrue(joined.substringAfter('\n').contains("#8 UDP DIRECT"))
        file.appendText("\n")
        assertEquals(joined, vm.copyAll(events))
    }

    @Test
    fun `route-only clipboard still works when there is no directory for a share file`() = runTest(dispatcher) {
        val events = listOf(RouteLogEvent(9, RouteNetwork.TCP, RoutePath.PROXY, 3))
        assertTrue(vm.copyAll(events).contains("#9 TCP PROXY"))
        assertEquals("", vm.copyFiltered(LogLevel.WARN, events))
        var ready: File? = File(tempDir, "sentinel")
        vm.createFilteredFile(LogLevel.INFO, events) { ready = it }
        runCurrent()
        assertNull(ready)
    }

    @Test
    fun `clearing logs releases a route-only filter but preserves an explicit application tag`() = runTest(dispatcher) {
        val observer = backgroundScope.launch(dispatcher) { vm.uiState.collect {} }
        try {
            vm.onTagFilter("route")
            runCurrent()
            assertEquals("route", vm.uiState.value.tagFilter)
            vm.clear()
            runCurrent()
            assertEquals(FILTER_ALL, vm.uiState.value.tagFilter)
            vm.onTagFilter("Engine")
            vm.clear()
            runCurrent()
            assertEquals("Engine", vm.uiState.value.tagFilter)
        } finally {
            observer.cancel()
        }
    }

    @Test
    fun `createFilteredFile returns null when no entries match`() = runTest(dispatcher) {
        initUnifiedLogger()
        UnifiedLogger.writeRawSync(logLine("INFO", "App", "info only"))
        var ready: File? = File(tempDir, "sentinel")

        vm.createFilteredFile(LogLevel.ERROR) { ready = it }
        runCurrent()

        assertNull(ready)
    }

    @Test
    fun `createFilteredFile returns null when logger file is absent`() = runTest(dispatcher) {
        var ready: File? = File(tempDir, "sentinel")

        vm.createFilteredFile(LogLevel.ERROR) { ready = it }
        runCurrent()

        assertNull(ready)
    }

    @Test
    fun `clear invalidates the visible tail even when the replacement has the same size`() = runTest(dispatcher) {
        initUnifiedLogger()
        val line = { message: String -> logLine("INFO", "Engine", message) }
        UnifiedLogger.writeRawSync(line("old"))
        val job = backgroundScope.launch(dispatcher) { vm.uiState.collect {} }
        try {
            runCurrent()
            assertEquals(listOf("old"), vm.uiState.value.entries.map { it.message })
            val before = vm.uiState.value.fileSize
            vm.clear()
            runCurrent()
            UnifiedLogger.writeRawSync(line("new"))
            assertEquals(before, UnifiedLogger.fileSize())
            advanceTimeBy(501)
            runCurrent()
            assertEquals(listOf("new"), vm.uiState.value.entries.map { it.message })
        } finally {
            job.cancel()
        }
    }

    @Test
    fun `uiState reflects logger file path and size`() = runTest(dispatcher) {
        initUnifiedLogger()
        UnifiedLogger.writeRawSync(logLine("ERROR", "App", "line"))
        val job = backgroundScope.launch(dispatcher) { vm.uiState.collect { } }

        try {
            runCurrent()
            advanceTimeBy(501L)
            runCurrent()

            val state = vm.uiState.value
            assertTrue(state.fileSize > 0)
            assertTrue(state.filePath.isNotBlank())
        } finally {
            job.cancel()
        }
    }

    private fun entry(
        tag: String = "T",
        level: LogLevel = LogLevel.INFO,
    ) = LogEntry(
        timestampMs = 0L,
        level = level,
        tag = tag,
        pid = 1,
        message = "m",
    )

    private fun initUnifiedLogger() {
        val context = mockk<Context>()
        every { context.filesDir } returns tempDir
        UnifiedLogger.init(context)
        UnifiedLogger.clear()
    }

    private fun logLine(
        level: String,
        tag: String,
        message: String,
    ): String = "2026-06-07 12:00:00.000 $level [test] $tag: $message"
}
