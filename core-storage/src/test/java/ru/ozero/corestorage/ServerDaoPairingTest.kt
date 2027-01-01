package ru.ozero.corestorage

import androidx.room.Room
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import ru.ozero.corestorage.entity.ServerEntity
import kotlin.test.assertEquals
import kotlin.test.assertNull

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class ServerDaoPairingTest {
    private lateinit var database: OzeroDatabase

    @Before
    fun setUp() {
        database = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), OzeroDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() = database.close()

    @Test
    fun `missing and identical selections leave stored servers unchanged`() = runBlocking {
        val dao = database.serverDao()
        val entry = server("entry")
        val exit = server("exit")
        dao.upsertAll(listOf(entry, exit))
        for (clear in listOf(false, true)) {
            dao.updateSelectedPair("entry", "entry", clear)
            dao.updateSelectedPair("missing", "exit", clear)
            dao.updateSelectedPair("entry", "missing", clear)
            dao.updateSelectedPair("", "", clear)
        }
        assertEquals(entry, dao.findById("entry"))
        assertEquals(exit, dao.findById("exit"))
        assertEquals(2, dao.getAllServers().size)
    }

    @Test
    fun `clear requires reciprocal links and preserves roles and other fields`() = runBlocking {
        val dao = database.serverDao()
        val entry = server("entry", pairId = "exit")
        val exit = server("exit", pairId = "entry", role = "exit")
        dao.upsertAll(listOf(entry, exit.copy(pairId = null)))
        dao.updateSelectedPair("entry", "exit", clear = true)
        assertEquals(entry, dao.findById("entry"))
        assertEquals(exit.copy(pairId = null), dao.findById("exit"))

        dao.upsertAll(listOf(entry.copy(pairId = null), exit))
        dao.updateSelectedPair("entry", "exit", clear = true)
        assertEquals(entry.copy(pairId = null), dao.findById("entry"))
        assertEquals(exit, dao.findById("exit"))

        dao.upsertAll(listOf(entry, exit))
        dao.updateSelectedPair("entry", "exit", clear = true)
        assertEquals(entry.copy(pairId = null), dao.findById("entry"))
        assertEquals(exit.copy(pairId = null), dao.findById("exit"))
    }

    @Test
    fun `pairing requires vless on both selections`() = runBlocking {
        val dao = database.serverDao()
        val entry = server("entry")
        val exit = server("exit")
        for ((first, second) in listOf(
            entry.copy(protocol = "trojan") to exit,
            entry to exit.copy(protocol = "trojan"),
        )) {
            dao.upsertAll(listOf(first, second))
            dao.updateSelectedPair("entry", "exit", clear = false)
            assertEquals(first, dao.findById("entry"))
            assertEquals(second, dao.findById("exit"))
        }
    }

    @Test
    fun `pairing detaches reciprocal old partners while retaining unrelated links`() = runBlocking {
        val dao = database.serverDao()
        val entry = server("entry", pairId = "old-entry")
        val exit = server("exit", pairId = "old-exit")
        val oldEntry = server("old-entry", pairId = "entry")
        val oldExit = server("old-exit", pairId = "someone-else")
        dao.upsertAll(listOf(entry, exit, oldEntry, oldExit))
        dao.updateSelectedPair("entry", "exit", clear = false)
        assertEquals(entry.copy(role = "entry", pairId = "exit"), dao.findById("entry"))
        assertEquals(exit.copy(role = "exit", pairId = "entry"), dao.findById("exit"))
        assertEquals(oldEntry.copy(pairId = null), dao.findById("old-entry"))
        assertEquals(oldExit, dao.findById("old-exit"))
    }

    @Test
    fun `pairing handles absent old partners self links and existing pair`() = runBlocking {
        val dao = database.serverDao()
        val entry = server("entry", pairId = "missing")
        val exit = server("exit", pairId = "exit")
        dao.upsertAll(listOf(entry, exit))
        dao.updateSelectedPair("entry", "exit", clear = false)
        assertEquals(entry.copy(role = "entry", pairId = "exit"), dao.findById("entry"))
        assertEquals(exit.copy(role = "exit", pairId = "entry"), dao.findById("exit"))
        assertNull(dao.findById("missing"))
        dao.updateSelectedPair("entry", "exit", clear = false)
        assertEquals(entry.copy(role = "entry", pairId = "exit"), dao.findById("entry"))
        assertEquals(exit.copy(role = "exit", pairId = "entry"), dao.findById("exit"))

        dao.upsertAll(listOf(entry.copy(pairId = null), exit.copy(pairId = null)))
        dao.updateSelectedPair("entry", "exit", clear = false)
        assertEquals(entry.copy(role = "entry", pairId = "exit"), dao.findById("entry"))
        assertEquals(exit.copy(role = "exit", pairId = "entry"), dao.findById("exit"))
    }

    private fun server(id: String, pairId: String? = null, role: String = "original") = ServerEntity(
        id = id,
        country = "US",
        role = role,
        protocol = "vless",
        uri = "$id.example",
        port = 443,
        pairId = pairId,
    )
}
