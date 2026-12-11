package ru.ozero.corestorage

import androidx.room.Room
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import ru.ozero.corestorage.entity.AppSplitRule
import ru.ozero.corestorage.entity.ServerEntity
import ru.ozero.corestorage.entity.SessionStatsEntity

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
