package ru.ozero.app.ui.stats

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import ru.ozero.corestorage.dao.SessionStatsDao
import ru.ozero.corestorage.entity.SessionStatsEntity
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
abstract class TrafficStatsViewModelFixture {
    private val dispatcher = StandardTestDispatcher()
    protected lateinit var dao: FakeSessionStatsDao

    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        dao = FakeSessionStatsDao()
    }

    @AfterEach
    fun tearDown() {
        Dispatchers.resetMain()
    }

    protected fun vm() = TrafficStatsViewModel(dao)

    private val sampleOrigin = System.currentTimeMillis() - 86_400_000L

    protected fun sample(
        id: Long,
        engineId: String = "byedpi",
        startedAt: Long = sampleOrigin + id * 1_000L,
        durationMs: Long = 5_000L,
        rxBytes: Long = 100L,
        txBytes: Long = 200L,
    ) = SessionStatsEntity(
        id = id,
        engineId = engineId,
        startedAt = startedAt,
        endedAt = startedAt + durationMs,
        rxBytes = rxBytes,
        txBytes = txBytes,
        durationMs = durationMs,
        finalStatus = SessionStatsEntity.STATUS_DISCONNECTED,
    )

    protected class FakeSessionStatsDao : SessionStatsDao {
        val flow = MutableStateFlow<List<SessionStatsEntity>>(emptyList())
        var lastObserveFromSince: Long = -1L
        var observeAllCalled: Boolean = false
        val deletedIds = mutableListOf<Long>()
        var clearCompletedCalls: Int = 0
        var failDelete: Boolean = false
        var cancelDelete: Boolean = false
        var failClear: Boolean = false

        override fun observeRecent(limit: Int): Flow<List<SessionStatsEntity>> = flow

        override fun observeFrom(since: Long): Flow<List<SessionStatsEntity>> {
            lastObserveFromSince = since
            return flow
        }

        override fun observeAll(): Flow<List<SessionStatsEntity>> {
            observeAllCalled = true
            return flow
        }

        override suspend fun insertStart(entity: SessionStatsEntity): Long = 0L

        override suspend fun updateEnd(
            id: Long,
            endedAt: Long,
            rxBytes: Long,
            txBytes: Long,
            durationMs: Long,
            finalStatus: String,
        ) = Unit

        override suspend fun deleteOlderThan(olderThan: Long): Int = 0

        override suspend fun deleteById(id: Long): Int {
            if (cancelDelete) throw CancellationException("synthetic cancelled history write")
            if (failDelete) throw IOException("synthetic local deletion failure")
            deletedIds += id
            flow.value = flow.value.filterNot { it.id == id }
            return 1
        }

        override suspend fun deleteCompleted(): Int {
            if (failClear) throw IOException("synthetic local clear failure")
            clearCompletedCalls += 1
            val count = flow.value.count { it.endedAt != null }
            flow.value = flow.value.filter { it.endedAt == null }
            return count
        }
    }
}
