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
import ru.ozero.app.logging.LogBuffer
import ru.ozero.app.logging.LogcatReader
import ru.ozero.app.logging.LogFileStore
import ru.ozero.app.logging.UnifiedLogger
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
abstract class LogsViewModelFixture {
    protected val dispatcher = StandardTestDispatcher()
    protected lateinit var buffer: LogBuffer
    protected lateinit var reader: LogcatReader
    protected lateinit var vm: LogsViewModel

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

    protected fun initUnifiedLogger() {
        val context = mockk<Context>()
        every { context.filesDir } returns tempDir
        UnifiedLogger.init(context)
        UnifiedLogger.clear()
    }

    protected fun logLine(
        level: String,
        tag: String,
        message: String,
    ): String = "2026-06-07 12:00:00.000 $level [test] $tag: $message"
}

@OptIn(ExperimentalCoroutinesApi::class)
class LogsViewModelClearTest : LogsViewModelFixture() {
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

}
