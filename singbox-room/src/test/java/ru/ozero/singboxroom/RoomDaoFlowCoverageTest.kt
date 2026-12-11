package ru.ozero.singboxroom

import androidx.room.Room
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import ru.ozero.singboxroom.entity.ProxyChainStep
import ru.ozero.singboxroom.entity.ProxyProfile
import ru.ozero.singboxroom.entity.SubscriptionGroup

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class RoomDaoFlowCoverageTest {
    private lateinit var db: SingboxDatabase

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(),
            SingboxDatabase::class.java,
        ).allowMainThreadQueries().build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `profile flows map nullable probe errors and distinguish missing rows`() = runBlocking {
        val groupId = db.subscriptionGroupDao().insert(SubscriptionGroup(name = "Flow group"))
        val dao = db.proxyProfileDao()
        val unprobedId = dao.insert(
            ProxyProfile(
                groupId = groupId,
                name = "Unprobed",
                beanBlob = byteArrayOf(1),
                protocolType = 1,
                userOrder = 1,
            ),
        )
        val failedId = dao.insert(
            ProxyProfile(
                groupId = groupId,
                name = "Failed probe",
                beanBlob = byteArrayOf(2),
                protocolType = 2,
                userOrder = 0,
                latencyMs = -2,
                probeError = "timeout",
                lastProbeAt = 123L,
            ),
        )

        assertNull(dao.getByIdFlow(-1L).first())
        assertEquals("Unprobed", dao.getByIdFlow(unprobedId).first()!!.name)
        assertEquals(listOf("Failed probe", "Unprobed"), dao.getAllFlow().first().map { it.name })
        assertEquals(
            listOf("timeout", null),
            dao.getByGroupIdFlow(groupId).first().map { it.probeError },
        )
        assertEquals(listOf(failedId), dao.getByGroupIdLimitedFlow(groupId, 1).first().map { it.id })
        assertTrue(dao.getByGroupIdFlow(groupId + 1L).first().isEmpty())
    }

    @Test
    fun `subscription group flow preserves nullable refresh error with default and populated fields`() = runBlocking {
        val dao = db.subscriptionGroupDao()
        dao.insert(SubscriptionGroup(name = "Never refreshed"))
        dao.insert(
            SubscriptionGroup(
                name = "Refresh failed",
                subscriptionUrl = "https://example.invalid/sub",
                isBuiltin = true,
                autoUpdate = false,
                lastAttemptAt = 456L,
                lastRefreshErrorCode = "network",
                lastServerCount = 3,
                userOrder = 1,
                allowInsecureTls = true,
            ),
        )

        val groups = dao.getAllFlow().first()

        assertEquals(listOf("Never refreshed", "Refresh failed"), groups.map { it.name })
        assertEquals(listOf(null, "network"), groups.map { it.lastRefreshErrorCode })
        assertEquals(456L, groups[1].lastAttemptAt)
        assertEquals(3, groups[1].lastServerCount)
        assertTrue(groups[1].isBuiltin)
        assertTrue(groups[1].allowInsecureTls)
    }

    @Test
    fun `proxy chain flow emits empty and ordered rows`() = runBlocking {
        val groupId = db.subscriptionGroupDao().insert(SubscriptionGroup(name = "Chain flow"))
        val profileDao = db.proxyProfileDao()
        val first = profileDao.insert(
            ProxyProfile(groupId = groupId, name = "First", beanBlob = byteArrayOf(1), protocolType = 1),
        )
        val second = profileDao.insert(
            ProxyProfile(groupId = groupId, name = "Second", beanBlob = byteArrayOf(2), protocolType = 2),
        )
        val dao = db.proxyChainDao()

        assertTrue(dao.getAllFlow().first().isEmpty())
        dao.insertAll(
            listOf(
                ProxyChainStep(profileId = second, userOrder = 1),
                ProxyChainStep(profileId = first, userOrder = 0),
            ),
        )

        assertEquals(listOf(first, second), dao.getAllFlow().first().map { it.profileId })
    }
}
