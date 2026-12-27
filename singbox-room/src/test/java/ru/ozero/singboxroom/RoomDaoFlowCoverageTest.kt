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
    fun `auto candidate limits exclude manual protocols before selecting rows`() = runBlocking {
        val group = db.subscriptionGroupDao().insert(SubscriptionGroup(name = "group"))
        val dao = db.proxyProfileDao()
        for ((order, protocol) in listOf(7, 8).withIndex()) {
            dao.insert(
                ProxyProfile(
                    groupId = group, name = "manual", beanBlob = byteArrayOf(1),
                    protocolType = protocol, userOrder = order,
                ),
            )
        }
        val ordinary = dao.insert(
            ProxyProfile(
                groupId = group, name = "ordinary", beanBlob = byteArrayOf(2),
                protocolType = 0, userOrder = 2,
            ),
        )
        assertEquals(listOf(ordinary), dao.getAutoCandidatesFlow(1).first().map { it.id })
        assertEquals(listOf(ordinary), dao.getAutoCandidatesByGroupId(group, 1).map { it.id })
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
        val expected = listOf(dao.getById(failedId)!!, dao.getById(unprobedId)!!)
        assertEquals(expected.first(), dao.getByIdFlow(failedId).first())
        assertEquals(expected, dao.getAllLimitedFlow(2).first())
        assertEquals(expected, dao.getAutoCandidatesFlow(2).first())
        assertEquals(expected, dao.getByGroupIdLimitedFlow(groupId, 2).first())
        assertEquals(expected, dao.getByGroupIdLimited(groupId, 2))
        assertEquals(expected, dao.getAutoCandidatesByGroupId(groupId, 2))
        assertEquals(expected, dao.getByGroupId(groupId))
        assertTrue(dao.getAutoCandidatesFlow(0).first().isEmpty())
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
    fun `group settings survive updates and builtin filtering across every lookup`() = runBlocking {
        val dao = db.subscriptionGroupDao()
        val custom = SubscriptionGroup(id = 3, name = "Custom", subscriptionUrl = "https://custom.example")
        val builtin = custom.copy(
            id = 4,
            name = "Builtin",
            subscriptionUrl = "https://builtin.example",
            isBuiltin = true,
            autoUpdate = false,
            updateWhenConnectedOnly = true,
            allowInsecureTls = true,
            lastRefreshErrorCode = "timeout",
        )
        dao.insert(custom)
        dao.insert(builtin)
        for (row in listOf(custom, builtin)) {
            dao.update(row)
            assertEquals(row, dao.getById(row.id))
            assertEquals(row, dao.getByUrl(row.subscriptionUrl))
        }
        assertNull(dao.getByUrl("https://absent.example"))
        assertEquals(listOf(custom, builtin), dao.getAll())
        assertEquals(dao.getAll(), dao.getAllFlow().first())
        assertEquals(listOf(builtin), dao.getBuiltins())

        val reset = custom.copy(id = builtin.id, isBuiltin = true)
        dao.update(reset)
        assertEquals(listOf(reset), dao.getBuiltins())
        assertEquals(1, dao.commitRefresh(reset.id, 0, 0, 10, "dns", 0, 0, 0, 0))
        assertEquals("dns", dao.getById(reset.id)?.lastRefreshErrorCode)
    }

    @Test
    fun `profile error is writable through batch insert and reversible through update`() = runBlocking {
        val groups = db.subscriptionGroupDao()
        val groupId = groups.insert(SubscriptionGroup(name = "Batch"))
        val profiles = db.proxyProfileDao()
        assertTrue(groups.getProfileIdsByGroupId(groupId).isEmpty())
        val failed = ProxyProfile(
            id = 42,
            groupId = groupId,
            name = "Failed",
            beanBlob = byteArrayOf(1),
            protocolType = 1,
            probeError = "timeout",
        )
        profiles.insertAll(listOf(failed))
        assertEquals(listOf(failed.id), groups.getProfileIdsByGroupId(groupId))
        assertEquals(failed, profiles.getById(failed.id))
        for (error in listOf(null, "dns")) {
            val changed = failed.copy(probeError = error)
            profiles.update(changed)
            assertTrue(profiles.getById(failed.id)!! in hashSetOf(changed))
        }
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
