package ru.ozero.app.ui.servers

import androidx.lifecycle.viewModelScope
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import ru.ozero.corestorage.dao.ServerDao
import ru.ozero.corestorage.entity.ServerEntity
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ServerSelectionRefreshTest {
    private val servers = MutableStateFlow<List<ServerEntity>>(emptyList())
    private val dao = mockk<ServerDao>()
    private lateinit var model: ServersViewModel
    private val entry = server("entry")
    private val exit = server("exit")

    private fun server(id: String) = ServerEntity(
        id = id, country = "DE", role = "single", protocol = "vless", uri = "vless://$id", port = 443,
    )

    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(StandardTestDispatcher())
        every { dao.observeAll() } returns servers
        coEvery { dao.updateSelectedPair(any(), any(), any()) } returns Unit
        model = ServersViewModel(dao)
    }

    @AfterEach
    fun tearDown() {
        model.viewModelScope.cancel()
        Dispatchers.resetMain()
    }

    @Test
    fun refreshedCatalogRevalidatesSelectionBeforeSaving() = runTest {
        servers.value = listOf(entry, exit)
        model.onEntrySelect(entry.id)
        model.onExitSelect(exit.id)
        runCurrent()
        assertTrue(assertIs<ServersUiState.Content>(model.uiState.value).canSave)

        servers.value = listOf(entry, exit.copy(protocol = "trojan"))
        runCurrent()
        assertFalse(assertIs<ServersUiState.Content>(model.uiState.value).canSave)
        model.onSavePair()
        runCurrent()
        coVerify(exactly = 0) { dao.updateSelectedPair(any(), any(), any()) }

        servers.value = emptyList()
        runCurrent()
        assertIs<ServersUiState.Empty>(model.uiState.value)
        model.onSavePair()
        model.onClearPair()
        runCurrent()
        coVerify(exactly = 0) { dao.updateSelectedPair(any(), any(), any()) }

        servers.value = listOf(entry, exit)
        runCurrent()
        val restored = assertIs<ServersUiState.Content>(model.uiState.value)
        assertTrue(restored.canSave)
        model.onSavePair()
        runCurrent()
        coVerify(exactly = 1) { dao.updateSelectedPair(entry.id, exit.id, false) }
    }

    @Test
    fun removedExitCannotBeClearedOrSavedUntilItReturns() = runTest {
        servers.value = listOf(entry, exit)
        model.onEntrySelect(entry.id)
        model.onExitSelect(exit.id)
        runCurrent()
        servers.value = listOf(entry)
        runCurrent()
        assertNull(assertIs<ServersUiState.Content>(model.uiState.value).exit)
        model.onClearPair()
        model.onSavePair()
        runCurrent()
        coVerify(exactly = 0) { dao.updateSelectedPair(any(), any(), any()) }
    }
}
