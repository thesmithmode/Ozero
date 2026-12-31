package ru.ozero.desktop

import androidx.compose.runtime.mutableStateOf
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDate
import java.util.concurrent.Executor
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.app.ui.settings.engines.SharedTrafficDay
import ru.ozero.desktop.settings.UrnetworkDesktopTrafficHistory

@OptIn(ExperimentalCoroutinesApi::class)
internal class UrnetworkHistoryRefreshTest {
    @TempDir
    lateinit var home: Path

    @Test
    fun `read failure keeps the displayed history and retries without reopening the screen`() = runTest {
        val today = LocalDate.now()
        val file = home.resolve("traffic.properties")
        val history = UrnetworkDesktopTrafficHistory(file)
        history.record(100, today.minusDays(1))
        history.record(1_124, today)
        val saved = Files.move(file, home.resolve("saved.properties"))
        Files.createDirectory(file)
        val previous = listOf(SharedTrafficDay(today.minusDays(1), 300))
        val displayed = mutableStateOf(previous)
        backgroundScope.launch {
            loadUrnetworkTrafficHistory(history, displayed, mutableStateOf(null), StandardTestDispatcher(testScheduler))
        }
        runCurrent()
        val afterFailure = displayed.value

        Files.delete(file)
        Files.move(saved, file)
        advanceTimeBy(60_000)
        runCurrent()
        val afterRecovery = displayed.value
        val expected = history.load(today)

        history.record(2_148, today)
        advanceTimeBy(60_000)
        runCurrent()
        assertAll(
            { assertEquals(previous, afterFailure) },
            { assertEquals(expected, afterRecovery) },
            { assertEquals(1_024L, displayed.value.lastOrNull()?.bytes) },
        )
    }

    @Test
    fun `a live recording wins over a disk snapshot waiting to return to the UI`() = runTest {
        val today = LocalDate.now()
        val history = UrnetworkDesktopTrafficHistory(home.resolve("traffic.properties"))
        history.record(50, today.minusDays(1))
        history.record(150, today)
        val displayed = mutableStateOf(emptyList<SharedTrafficDay>())
        val recorded = mutableStateOf<Pair<LocalDate, Long>?>(null)
        val disk = ArrayDeque<Runnable>()
        val io = Executor(disk::addLast).asCoroutineDispatcher()
        backgroundScope.launch {
            loadUrnetworkTrafficHistory(history, displayed, recorded, io)
        }
        runCurrent()
        disk.removeFirst().run()

        // The connected service records the new cumulative total before the suspended loader resumes.
        history.record(550, today)
        displayed.value = history.load(today)
        recorded.value = today to 550L
        runCurrent()
        assertEquals(500L, displayed.value.last().bytes)
    }
}
