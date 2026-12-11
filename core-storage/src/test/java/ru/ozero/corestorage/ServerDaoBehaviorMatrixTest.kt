package ru.ozero.corestorage

import androidx.room.Room
import kotlinx.coroutines.flow.first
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
class ServerDaoBehaviorMatrixTest {
    private lateinit var database: OzeroDatabase

    @Before
    fun setUp() {
        database = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), OzeroDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun `query matrix filters live rows and applies stable priority then recency order`() = runBlocking {
        val dao = database.serverDao()
        val rows = listOf(
            server("late-low", priority = 2, checkedAt = 10, alive = true),
            server("early-low", priority = 1, checkedAt = 1, alive = true),
            server("recent-low", priority = 1, checkedAt = 20, alive = true),
            server("dead-high", priority = 0, checkedAt = 100, alive = false),
        )
        dao.upsertAll(rows)

        assertEquals(
            listOf("dead-high", "recent-low", "early-low", "late-low"),
            dao.observeAll().first().map { it.id },
        )
        assertEquals(
            listOf("recent-low", "early-low", "late-low"),
            dao.getLiveServers().map { it.id },
        )
        assertEquals(listOf("dead-high", "recent-low", "early-low", "late-low"), dao.getAllServers().map { it.id })
        assertEquals(rows[1], dao.findById("early-low"))
        assertNull(dao.findById("missing"))
    }

    @Test
    fun `mutation matrix upserts pairs replaces conflicts updates liveness and deletes`() = runBlocking {
        val dao = database.serverDao()
        val original = server("entry", priority = 4, checkedAt = 10)
        dao.upsertPair(original, server("exit", priority = 5, checkedAt = 20))
        dao.upsertAll(listOf(original.copy(country = "CA", priority = 2, isAlive = false)))

        assertEquals("CA", dao.findById("entry")?.country)
        assertEquals(false, dao.findById("entry")?.isAlive)

        dao.setAlive("entry", alive = true, ts = 99)
        assertEquals(true, dao.findById("entry")?.isAlive)
        assertEquals(99L, dao.findById("entry")?.lastCheckedAt)

        dao.deleteById("exit")
        dao.deleteById("missing")
        assertNull(dao.findById("exit"))
        assertEquals(listOf("entry"), dao.getAllServers().map { it.id })

        dao.deleteAll()
        assertEquals(emptyList(), dao.observeAll().first())
        assertEquals(emptyList(), dao.getLiveServers())
    }

    private fun server(
        id: String,
        priority: Int,
        checkedAt: Long,
        alive: Boolean = true,
    ) = ServerEntity(
        id = id,
        country = "US",
        role = "entry",
        protocol = "vless",
        uri = "$id.example",
        port = 443,
        priority = priority,
        isAlive = alive,
        lastCheckedAt = checkedAt,
    )
}
