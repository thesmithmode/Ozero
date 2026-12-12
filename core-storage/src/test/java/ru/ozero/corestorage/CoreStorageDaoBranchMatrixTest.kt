package ru.ozero.corestorage

import androidx.room.Room
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import ru.ozero.corestorage.entity.AppSplitRule
import ru.ozero.corestorage.entity.ServerEntity
import ru.ozero.corestorage.entity.SessionStatsEntity
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class CoreStorageDaoBranchMatrixTest {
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
    fun `server DAO handles nullable pair IDs empty batches conflict replacement and missing updates`() = runBlocking {
        val dao = database.serverDao()
        dao.upsertAll(emptyList())
        dao.upsertPair(
            server(id = "shared", pairId = "pair-A", alive = true),
            server(id = "shared", pairId = null, alive = false),
        )
        dao.upsert(server(id = "paired", pairId = "pair-B"))

        assertEquals(null, dao.findById("shared")?.pairId)
        assertEquals("pair-B", dao.findById("paired")?.pairId)
        assertEquals(false, dao.findById("shared")?.isAlive)

        dao.setAlive("missing", alive = true, ts = 10L)
        dao.setAlive("shared", alive = true, ts = 20L)
        assertEquals(true, dao.getLiveServers().single { it.id == "shared" }.isAlive)
        assertEquals(20L, dao.findById("shared")?.lastCheckedAt)
    }

    @Test
    fun `session completion handles missing rows and zero recent limit while retaining running rows`() = runBlocking {
        val dao = database.sessionStatsDao()
        dao.updateEnd(
            id = -1L,
            endedAt = 10L,
            rxBytes = 1L,
            txBytes = 2L,
            durationMs = 3L,
            finalStatus = SessionStatsEntity.STATUS_FAILED,
        )
        dao.insertStart(
            SessionStatsEntity(engineId = "engine", startedAt = 30L),
        )
        val olderCompletedId = dao.insertStart(
            SessionStatsEntity(engineId = "engine", startedAt = 5L),
        )
        dao.updateEnd(
            id = olderCompletedId,
            endedAt = 6L,
            rxBytes = 1L,
            txBytes = 1L,
            durationMs = 1L,
            finalStatus = SessionStatsEntity.STATUS_DISCONNECTED,
        )
        val completedId = dao.insertStart(
            SessionStatsEntity(engineId = "engine", startedAt = 20L),
        )
        dao.updateEnd(
            id = completedId,
            endedAt = 30L,
            rxBytes = 11L,
            txBytes = 12L,
            durationMs = 10L,
            finalStatus = SessionStatsEntity.STATUS_DISCONNECTED,
        )

        assertEquals(emptyList<SessionStatsEntity>(), dao.observeRecent(limit = 0).first())
        assertEquals(listOf(completedId), dao.observeRecent(limit = 1).first().map { it.id })
        assertEquals(listOf(completedId), dao.observeFrom(since = 20L).first().map { it.id })
        assertEquals(1, dao.deleteOlderThan(10L))
        assertEquals(0, dao.deleteById(-1L))
        assertEquals(1, dao.deleteCompleted())
        assertEquals(0, dao.deleteById(completedId))
        assertEquals(emptyList<SessionStatsEntity>(), dao.observeRecent().first())
    }

    @Test
    fun `split rule replacement clears on empty input and re-adds a changed package rule`() = runBlocking {
        val dao = database.appSplitRuleDao()
        dao.replaceAll(listOf(AppSplitRule("com.example.old", isExcluded = false)))
        dao.replaceAll(emptyList())
        assertEquals(emptyList<AppSplitRule>(), dao.observeAll().first())

        dao.replaceAll(
            listOf(
                AppSplitRule("com.example.keep", isExcluded = true),
                AppSplitRule("com.example.keep", isExcluded = false),
            ),
        )
        assertEquals(listOf(AppSplitRule("com.example.keep", isExcluded = false)), dao.observeAll().first())
    }

    @Test
    fun `paired and unpaired servers retain their identifiers across all read paths`() = runBlocking {
        val dao = database.serverDao()
        val entry = server("entry", "pair").copy(priority = 1)
        val exit = server("exit", null).copy(priority = 2)
        dao.upsertAll(listOf(entry, exit))

        assertEquals(listOf(entry, exit), dao.observeAll().first())
        assertEquals(listOf(entry, exit), dao.getAllServers())
        assertEquals(listOf(entry, exit), dao.getLiveServers())

        dao.setAlive("entry", alive = false, ts = 42)
        assertEquals(listOf(exit), dao.getLiveServers())
        assertEquals(entry.copy(isAlive = false, lastCheckedAt = 42), dao.findById("entry"))
    }

    @Test
    fun `clearing tables inside an abandoned transaction restores the original rows`() = runBlocking {
        val dao = database.serverDao()
        val entry = server("entry", "pair")
        dao.upsert(entry)
        val sqlite = database.openHelper.writableDatabase

        sqlite.beginTransaction()
        try {
            database.clearAllTables()
            sqlite.query("SELECT COUNT(*) FROM servers").use {
                assertTrue(it.moveToFirst())
                assertEquals(0, it.getInt(0))
            }
        } finally {
            sqlite.endTransaction()
        }

        assertEquals(listOf(entry), dao.getAllServers())
    }

    @Test
    fun `simultaneous first access publishes a single instance of each DAO`() {
        val executor = Executors.newFixedThreadPool(4)
        try {
            val accessors = listOf<() -> Any>(database::serverDao, database::sessionStatsDao, database::appSplitRuleDao)
            for (getDao in accessors) {
                val started = CountDownLatch(4)
                val lookups = synchronized(database) {
                    val tasks = List(4) {
                        executor.submit(
                            Callable {
                                started.countDown()
                                getDao()
                            },
                        )
                    }
                    assertTrue(started.await(5, TimeUnit.SECONDS))
                    tasks
                }
                val first = lookups.first().get(5, TimeUnit.SECONDS)
                lookups.forEach { assertSame(first, it.get(5, TimeUnit.SECONDS)) }
                assertSame(first, getDao())
            }
        } finally {
            executor.shutdownNow()
        }
    }

    private fun server(
        id: String,
        pairId: String?,
        alive: Boolean = true,
    ) = ServerEntity(
        id = id,
        country = "US",
        role = "entry",
        protocol = "vless",
        uri = "$id.example",
        port = 443,
        isAlive = alive,
        pairId = pairId,
    )
}
