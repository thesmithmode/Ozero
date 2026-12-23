package ru.ozero.singboxroom

import androidx.room.Room
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import ru.ozero.singboxroom.entity.ProxyChainStep
import ru.ozero.singboxroom.entity.ProxyProfile
import ru.ozero.singboxroom.entity.RestoreCommit
import ru.ozero.singboxroom.entity.SubscriptionGroup

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SingboxRoomDaoMutationBranchMatrixTest {
    private lateinit var database: SingboxDatabase

    @Before
    fun setUp() {
        database = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), SingboxDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun `concurrent first access shares one DAO per table`() {
        assertSharedDao(database::subscriptionGroupDao)
        assertSharedDao(database::proxyProfileDao)
        assertSharedDao(database::proxyChainDao)
        assertSharedDao(database::restoreCommitDao)
    }

    @Test
    fun `restore marker tracks only the latest committed slot and is cleared with the database`() = runBlocking {
        val commits = database.restoreCommitDao()
        assertNull(commits.latest())

        commits.record(RestoreCommit(token = "first"))
        commits.record(RestoreCommit(token = "other", slot = 2))
        assertEquals("first", commits.latest())

        commits.record(RestoreCommit(token = "second"))
        assertEquals("second", commits.latest())
        withContext(Dispatchers.IO) { database.clearAllTables() }
        assertNull(commits.latest())
    }

    @Test
    fun `group reads preserve both values of every boolean setting`() = runBlocking {
        val groups = database.subscriptionGroupDao()
        val enabled = SubscriptionGroup(
            name = "Enabled",
            isBuiltin = true,
            autoUpdate = true,
            updateWhenConnectedOnly = true,
            allowInsecureTls = true,
            lastRefreshErrorCode = "timeout",
        )
        val disabled = SubscriptionGroup(
            name = "Disabled",
            isBuiltin = false,
            autoUpdate = false,
            updateWhenConnectedOnly = false,
            allowInsecureTls = false,
        )
        val enabledId = groups.insert(enabled)
        val disabledId = groups.insert(disabled)

        assertEquals(enabled.copy(id = enabledId), groups.getById(enabledId))
        assertEquals(disabled.copy(id = disabledId), groups.getById(disabledId))
        assertEquals(setOf(enabledId, disabledId), groups.getAll().map { it.id }.toSet())
    }

    private fun <T> assertSharedDao(create: () -> T) {
        val lookup = FutureTask { create() }
        val worker = Thread(lookup)
        val first = synchronized(database) {
            worker.start()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (worker.state != Thread.State.BLOCKED && !lookup.isDone && System.nanoTime() < deadline) {
                Thread.yield()
            }
            create()
        }
        assertSame(first, lookup.get(5, TimeUnit.SECONDS))
        assertSame(first, create())
    }

    @Test
    fun `clearing tables participates in the outer transaction rollback`() = runBlocking {
        val groups = database.subscriptionGroupDao()
        val id = groups.insert(SubscriptionGroup(name = "Original"))
        val connection = database.openHelper.writableDatabase
        connection.beginTransaction()
        try {
            database.clearAllTables()
            assertTrue(connection.inTransaction())
            connection.query("SELECT COUNT(*) FROM subscription_groups").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(0, cursor.getInt(0))
            }
        } finally {
            connection.endTransaction()
        }
        assertEquals("Original", groups.getById(id)?.name)
    }

    @Test
    fun `profile batch insert and conditional probe writes distinguish conflict stale state and missing row`() =
        runBlocking {
            val groupId = database.subscriptionGroupDao().insert(SubscriptionGroup(name = "Profiles"))
            val dao = database.proxyProfileDao()
            val original = profile(groupId, "Stable", id = 41L, blob = byteArrayOf(4, 1))
            dao.insert(original)

            val insertResults = dao.insertAllIgnoringConflicts(
                listOf(
                    profile(groupId, "Conflicting row", id = original.id, blob = byteArrayOf(9)),
                    profile(groupId, "New row", blob = byteArrayOf(2)),
                ),
            )
            assertEquals(-1L, insertResults.first())
            assertTrue(insertResults.last() > 0L)
            assertEquals("Stable", dao.getById(original.id)?.name)

            assertEquals(
                1,
                dao.updateProbeResultIfCurrent(
                    id = original.id,
                    protocolType = original.protocolType,
                    beanBlob = original.beanBlob,
                    latency = 44,
                    probeError = null,
                    lastProbeAt = 90L,
                ),
            )
            assertEquals(
                0,
                dao.updateProbeResultIfCurrent(
                    id = original.id,
                    protocolType = original.protocolType,
                    beanBlob = byteArrayOf(9),
                    latency = -2,
                    probeError = "stale",
                    lastProbeAt = 91L,
                ),
            )
            assertEquals(
                0,
                dao.updateProbeResultIfCurrent(
                    id = original.id,
                    protocolType = original.protocolType + 1,
                    beanBlob = original.beanBlob,
                    latency = -2,
                    probeError = "wrong protocol",
                    lastProbeAt = 92L,
                ),
            )
            assertEquals(
                0,
                dao.updateProbeResultIfCurrent(
                    id = Long.MAX_VALUE,
                    protocolType = original.protocolType,
                    beanBlob = original.beanBlob,
                    latency = 0,
                    probeError = null,
                    lastProbeAt = 93L,
                ),
            )
            assertEquals(44, dao.getById(original.id)?.latencyMs)
            assertNull(dao.getById(original.id)?.probeError)

            dao.deleteByIds(emptyList())
            dao.deleteByIds(listOf(Long.MAX_VALUE))
            assertEquals(2, dao.countByGroupId(groupId))
        }

    @Test
    fun `chain DAO delete by profile IDs handles empty absent and present ID sets`() = runBlocking {
        val groupId = database.subscriptionGroupDao().insert(SubscriptionGroup(name = "Chains"))
        val profiles = database.proxyProfileDao()
        val firstId = profiles.insert(profile(groupId, "First"))
        val secondId = profiles.insert(profile(groupId, "Second"))
        val chain = database.proxyChainDao()
        chain.insertAll(
            listOf(
                ProxyChainStep(profileId = firstId, userOrder = 0),
                ProxyChainStep(profileId = secondId, userOrder = 1),
            ),
        )

        chain.deleteByProfileIds(emptySet())
        chain.deleteByProfileIds(setOf(Long.MAX_VALUE))
        assertEquals(listOf(firstId, secondId), chain.getAll().map { it.profileId })

        chain.deleteByProfileIds(setOf(firstId))
        assertEquals(listOf(secondId), chain.getAll().map { it.profileId })
        chain.clear()
        assertTrue(chain.getAll().isEmpty())
    }

    @Test
    fun `subscription group refresh supports null error clear and insecure setting toggles`() = runBlocking {
        val dao = database.subscriptionGroupDao()
        val id = dao.insert(
            SubscriptionGroup(
                name = "Refresh state",
                lastRefreshErrorCode = "network",
                allowInsecureTls = false,
            ),
        )

        dao.updateAllowInsecureTls(id, enabled = true)
        assertTrue(dao.getById(id)?.allowInsecureTls == true)
        assertEquals(1, dao.tryBeginRefresh(id, expectedGeneration = 0L, attemptAt = 10L))
        assertEquals(0, dao.tryBeginRefresh(id, expectedGeneration = 0L, attemptAt = 20L))
        assertEquals(
            0,
            dao.commitRefresh(
                id = id,
                refreshGeneration = 0L,
                lastUpdated = 1L,
                lastAttemptAt = 2L,
                lastRefreshErrorCode = null,
                lastServerCount = 0,
                bytesUsed = 0L,
                bytesRemaining = 0L,
                expiryDate = 0L,
            ),
        )
        assertEquals(
            1,
            dao.commitRefresh(
                id = id,
                refreshGeneration = 1L,
                lastUpdated = 3L,
                lastAttemptAt = 10L,
                lastRefreshErrorCode = null,
                lastServerCount = 2,
                bytesUsed = 5L,
                bytesRemaining = 6L,
                expiryDate = 7L,
            ),
        )
        assertEquals(null, dao.getById(id)?.lastRefreshErrorCode)
        assertEquals(2, dao.getById(id)?.lastServerCount)
        assertTrue(dao.getById(id)?.allowInsecureTls == true)
        dao.updateAllowInsecureTls(id, enabled = false)
        assertFalse(dao.getById(id)?.allowInsecureTls ?: true)
    }

    private fun profile(
        groupId: Long,
        name: String,
        id: Long = 0L,
        blob: ByteArray = name.encodeToByteArray(),
    ) = ProxyProfile(
        id = id,
        groupId = groupId,
        name = name,
        beanBlob = blob,
        protocolType = 1,
    )
}
