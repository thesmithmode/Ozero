package ru.ozero.app.ui.servers

import android.database.sqlite.SQLiteDiskIOException
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteFullException
import androidx.lifecycle.viewModelScope
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.just
import io.mockk.Runs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.test.resetMain
import org.junit.jupiter.api.Test
import ru.ozero.app.logging.AppLogger
import ru.ozero.corestorage.dao.ServerDao
import ru.ozero.corestorage.entity.ServerEntity
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ServersWriteRecoveryTest {
    private fun row(id: String, pair: String? = null) = ServerEntity(
        id = id, country = "DE", role = "single", protocol = "vless", uri = "vless://$id", port = 443, pairId = pair,
    )

    @Test
    fun failedPairSavePreservesRecordsAndCanRetry() = verifyRetry(
        clear = false,
        failure = SQLiteFullException("fixture database full"),
    )

    @Test
    fun failedPairClearPreservesRecordsAndCanRetry() = verifyRetry(
        clear = true,
        failure = SQLiteDiskIOException("fixture database I/O"),
    )

    private fun verifyRetry(clear: Boolean, failure: SQLiteException) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        mockkObject(AppLogger)
        every { AppLogger.w(any(), any()) } just Runs
        val entry = row("a", "b".takeIf { clear })
        val exit = row("b", "a".takeIf { clear })
        val other = row("other")
        val initial = listOf(entry, exit, other)
        val result = listOf(
            entry.copy(pairId = "b".takeUnless { clear }),
            exit.copy(pairId = "a".takeUnless { clear }),
            other,
        )
        val rows = MutableStateFlow(initial)
        val dao = mockk<ServerDao>()
        every { dao.observeAll() } returns rows
        var attempts = 0
        coEvery { dao.updateSelectedPair("a", "b", clear) } coAnswers {
            if (++attempts == 1) throw failure
            rows.value = result
        }
        val model = ServersViewModel(dao)
        try {
            model.onEntrySelect("a")
            model.onExitSelect("b")
            advanceUntilIdle()
            assertSelected(model, initial)
            if (clear) model.onClearPair() else model.onSavePair()
            advanceUntilIdle()
            assertEquals(initial, rows.value)
            assertSelected(model, initial)
            if (clear) model.onClearPair() else model.onSavePair()
            advanceUntilIdle()
            assertEquals(result, rows.value)
            assertSelected(model, result)
            coVerify(exactly = 2) { dao.updateSelectedPair("a", "b", clear) }
        } finally {
            model.viewModelScope.cancel()
            Dispatchers.resetMain()
            unmockkObject(AppLogger)
        }
    }

    private fun assertSelected(model: ServersViewModel, rows: List<ServerEntity>) {
        val content = assertIs<ServersUiState.Content>(model.uiState.value)
        assertEquals(rows, content.servers)
        assertEquals("a", content.entryId)
        assertEquals("b", content.exitId)
        assertTrue(content.canSave)
    }
}
