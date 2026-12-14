package ru.ozero.app.ui.servers

import androidx.lifecycle.viewModelScope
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
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ServerPairRefreshTest {
    private val dispatcher = StandardTestDispatcher()
    private fun server(id: String) = ServerEntity(id, "DE", "single", "vless", "vless://$id", 443)
    private val rows = MutableStateFlow(listOf(server("a"), server("b"), server("c")))
    private val writes = mutableListOf<ServerEntity>()
    private val dao = object : ServerDao {
        override fun observeAll() = rows
        override suspend fun findById(id: String) = rows.value.find { it.id == id }
        override suspend fun getAllServers() = rows.value
        override suspend fun getLiveServers() = rows.value.filter { it.isAlive }
        override suspend fun upsert(server: ServerEntity) {
            writes.add(server)
            rows.value = rows.value.filterNot { it.id == server.id } + server
        }
        override suspend fun upsertAll(servers: List<ServerEntity>) = servers.forEach { upsert(it) }
        override suspend fun deleteAll() {
            rows.value = emptyList()
        }
        override suspend fun deleteById(id: String) {
            rows.value = rows.value.filterNot { it.id == id }
        }
        override suspend fun setAlive(id: String, alive: Boolean, ts: Long) {
            rows.value = rows.value.map { if (it.id == id) it.copy(isAlive = alive, lastCheckedAt = ts) else it }
        }
    }
    private lateinit var vm: ServersViewModel

    @BeforeEach
    fun setup() {
        Dispatchers.setMain(dispatcher)
        vm = ServersViewModel(dao)
        vm.onEntrySelect("a")
        vm.onExitSelect("b")
    }

    @AfterEach
    fun cleanup() {
        vm.viewModelScope.cancel()
        Dispatchers.resetMain()
    }

    @Test
    fun delayedSaveCannotRecreateDeletedServer() = runTest(dispatcher) {
        runCurrent()
        vm.onSavePair()
        dao.deleteById("b")
        runCurrent()
        assertNull(dao.findById("b"))
        assertTrue(writes.isEmpty())
    }

    @Test
    fun delayedSavePreservesLatestProbeAndProtocolChanges() = runTest(dispatcher) {
        runCurrent()
        vm.onSavePair()
        dao.setAlive("a", false, 42)
        runCurrent()
        assertEquals(
            server("a").copy(role = "entry", pairId = "b", isAlive = false, lastCheckedAt = 42),
            dao.findById("a"),
        )
        vm.onSavePair()
        writes.clear()
        rows.value = rows.value.map { if (it.id == "b") it.copy(protocol = "other") else it }
        runCurrent()
        assertTrue(writes.isEmpty())
    }

    @Test
    fun staleClearDoesNotUnlinkAnotherPair() = runTest(dispatcher) {
        runCurrent()
        vm.onSavePair()
        runCurrent()
        vm.onClearPair()
        rows.value = listOf(server("a").copy(pairId = "c"), server("b"), server("c").copy(pairId = "a"))
        runCurrent()
        assertEquals("c", dao.findById("a")?.pairId)
        assertEquals("a", dao.findById("c")?.pairId)
    }

    @Test
    fun replacingPairDetachesPreviousCounterpartAndClearsOnlyCurrentPair() = runTest(dispatcher) {
        runCurrent()
        vm.onSavePair()
        runCurrent()
        vm.onExitSelect("c")
        runCurrent()
        vm.onSavePair()
        runCurrent()
        assertNull(dao.findById("b")?.pairId)
        assertEquals("c", dao.findById("a")?.pairId)
        vm.onClearPair()
        runCurrent()
        assertTrue(rows.value.all { it.pairId == null })
    }

    @Test
    fun loadingEmptyAndMissingEntryIgnoreActions() = runTest(dispatcher) {
        vm.onSavePair()
        vm.onClearPair()
        dao.deleteAll()
        runCurrent()
        vm.onSavePair()
        vm.onClearPair()
        rows.value = listOf(server("b"))
        runCurrent()
        vm.onClearPair()
        runCurrent()
        assertTrue(writes.isEmpty())
    }
}
