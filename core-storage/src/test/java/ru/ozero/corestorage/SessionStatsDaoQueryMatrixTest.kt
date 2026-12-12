package ru.ozero.corestorage

import androidx.room.Room
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import ru.ozero.corestorage.entity.SessionStatsEntity
import ru.ozero.corestorage.entity.AppSplitRule
import ru.ozero.corestorage.entity.ServerEntity
import kotlin.test.assertEquals
import kotlin.test.assertSame

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class SessionStatsDaoQueryMatrixTest {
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
    fun `observeFrom and observeAll filter completed rows and preserve their order`() = runBlocking {
        val dao = database.sessionStatsDao()
        dao.insertStart(completed("older", startedAt = 10, endedAt = 15))
        dao.insertStart(running("active", startedAt = 20))
        dao.insertStart(completed("newer", startedAt = 30, endedAt = 45))
        dao.insertStart(completed("boundary", startedAt = 20, endedAt = 28))

        assertEquals(
            listOf("boundary", "newer"),
            dao.observeFrom(since = 20).first().map { it.engineId },
        )
        assertEquals(
            listOf("older", "boundary", "newer"),
            dao.observeAll().first().map { it.engineId },
        )
        assertEquals(listOf(28L, 45L), dao.observeFrom(since = 20).first().takeLast(2).map { it.endedAt })
    }

    @Test
    fun `delete queries report affected rows and retain active sessions`() = runBlocking {
        val dao = database.sessionStatsDao()
        val old = dao.insertStart(completed("old", startedAt = 10, endedAt = 20))
        val keep = dao.insertStart(completed("keep", startedAt = 30, endedAt = 40))
        dao.insertStart(running("active", startedAt = 50))

        assertEquals(1, dao.deleteOlderThan(olderThan = 20))
        assertEquals(0, dao.deleteOlderThan(olderThan = 20))
        assertEquals(0, dao.deleteById(old))
        assertEquals(1, dao.deleteById(keep))

        dao.insertStart(running("active-to-clear", startedAt = 60))
        dao.insertStart(completed("completed-to-clear", startedAt = 70, endedAt = 80))
        assertEquals(1, dao.deleteCompleted())
        assertEquals(0, dao.deleteCompleted())
        assertEquals(2, rowCount()) // deleteCompleted leaves the two active rows intact.
        assertEquals(2, dao.deleteOlderThan(Long.MAX_VALUE))
        assertEquals(0, rowCount())
    }

    @Test
    fun `database clears all entity tables and returns cached DAO instances`() = runBlocking {
        val servers = database.serverDao()
        val splitRules = database.appSplitRuleDao()
        val stats = database.sessionStatsDao()
        assertSame(servers, database.serverDao())
        assertSame(splitRules, database.appSplitRuleDao())
        assertSame(stats, database.sessionStatsDao())

        servers.upsert(ServerEntity("server", "US", "entry", "vless", "host", 443))
        splitRules.upsert(AppSplitRule("org.example.app"))
        stats.insertStart(completed("WARP", startedAt = 1, endedAt = 2))

        database.clearAllTables()

        assertEquals(emptyList(), servers.getAllServers())
        assertEquals(emptyList(), splitRules.observeAll().first())
        assertEquals(emptyList(), stats.observeAll().first())
    }

    @Test
    fun `one recent subscription tracks completion eviction and deletion while hiding active sessions`() = runBlocking {
        val dao = database.sessionStatsDao()
        val previous = completed("older", startedAt = 10, endedAt = 15)
        val previousId = dao.insertStart(previous)
        val active = running("pending", startedAt = 20)
        val activeId = dao.insertStart(active)
        dao.insertStart(running("still running", startedAt = 30))

        val updates = Channel<List<SessionStatsEntity>>(Channel.UNLIMITED)
        val collector = launch {
            dao.observeRecent(limit = 1).distinctUntilChanged().collect { updates.send(it) }
        }
        try {
            withTimeout(10_000L) {
                val previousRows = listOf(previous.copy(id = previousId))
                assertEquals(previousRows, updates.receive())
                val status = SessionStatsEntity.STATUS_FAILED
                dao.updateEnd(activeId, endedAt = 28, rxBytes = 41, txBytes = 52, durationMs = 8, finalStatus = status)
                val finished = active.copy(
                    id = activeId,
                    endedAt = 28,
                    rxBytes = 41,
                    txBytes = 52,
                    durationMs = 8,
                    finalStatus = status,
                )
                assertEquals(listOf(finished), updates.receive())
                assertEquals(1, dao.deleteById(activeId))
                assertEquals(previousRows, updates.receive())
                assertEquals(1, dao.deleteCompleted())
                assertEquals(emptyList(), updates.receive())
                assertEquals(1, rowCount())
            }
        } finally {
            collector.cancel()
            collector.join()
            updates.close()
        }
    }

    private fun rowCount(): Int =
        database.openHelper.readableDatabase.query("SELECT COUNT(*) FROM session_stats").use { cursor ->
            check(cursor.moveToFirst())
            cursor.getInt(0)
        }

    private fun completed(engineId: String, startedAt: Long, endedAt: Long) = SessionStatsEntity(
        engineId = engineId,
        startedAt = startedAt,
        endedAt = endedAt,
        rxBytes = 10,
        txBytes = 20,
        durationMs = endedAt - startedAt,
        finalStatus = SessionStatsEntity.STATUS_DISCONNECTED,
    )

    private fun running(engineId: String, startedAt: Long) = SessionStatsEntity(
        engineId = engineId,
        startedAt = startedAt,
        finalStatus = SessionStatsEntity.STATUS_RUNNING,
    )
}
