package ru.ozero.singboxroom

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
import ru.ozero.singboxroom.dao.ChainEditorStep
import ru.ozero.singboxroom.dao.UNAVAILABLE_CHAIN_PROTOCOL
import ru.ozero.singboxroom.entity.ProxyProfile
import ru.ozero.singboxroom.entity.SubscriptionGroup

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ProxyChainDaoTest {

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
    fun `replace stores ordered profile ids`() = runBlocking {
        val groupId = db.subscriptionGroupDao().insert(SubscriptionGroup(name = "G"))
        val first = db.proxyProfileDao().insert(makeProfile(groupId, "RU"))
        val second = db.proxyProfileDao().insert(makeProfile(groupId, "EU"))

        db.proxyChainDao().replace(listOf(first, second))

        val steps = db.proxyChainDao().getAll()
        assertEquals(listOf(first, second), steps.map { it.profileId })
        assertEquals(listOf(0, 1), steps.map { it.userOrder })
    }

    @Test
    fun `profile delete removes chain step`() = runBlocking {
        val groupId = db.subscriptionGroupDao().insert(SubscriptionGroup(name = "G"))
        val profile = db.proxyProfileDao().insert(makeProfile(groupId, "RU"))
        db.proxyChainDao().replace(listOf(profile))

        db.proxyProfileDao().delete(requireNotNull(db.proxyProfileDao().getById(profile)))

        assertEquals(emptyList<Long>(), db.proxyChainDao().getAll().map { it.profileId })
    }

    @Test
    fun `explicit profile cleanup removes only matching chain steps`() = runBlocking {
        val groupId = db.subscriptionGroupDao().insert(SubscriptionGroup(name = "G"))
        val first = db.proxyProfileDao().insert(makeProfile(groupId, "RU"))
        val second = db.proxyProfileDao().insert(makeProfile(groupId, "EU"))
        db.proxyChainDao().replace(listOf(first, second))

        db.proxyChainDao().deleteByProfileIds(setOf(first))

        assertEquals(listOf(second), db.proxyChainDao().getAll().map { it.profileId })
    }

    @Test
    fun `missing chain references remain editable and are removed only when unreferenced`() = runBlocking {
        val groupId = db.subscriptionGroupDao().insert(SubscriptionGroup(name = "G"))
        val profiles = db.proxyProfileDao()
        val chain = db.proxyChainDao()
        val available = profiles.insert(makeProfile(groupId, "Available"))
        val missingA = profiles.insert(
            makeProfile(groupId, "Missing A").copy(protocolType = UNAVAILABLE_CHAIN_PROTOCOL),
        )
        val missingB = profiles.insert(
            makeProfile(groupId, "Missing B").copy(protocolType = UNAVAILABLE_CHAIN_PROTOCOL, probeError = "offline"),
        )
        chain.replace(listOf(missingA, available, missingB))

        assertEquals(
            listOf(
                ChainEditorStep(missingA, "Missing A"), ChainEditorStep(available, null),
                ChainEditorStep(missingB, "Missing B"),
            ),
            chain.getEditorStepsFlow().first(),
        )
        assertEquals(listOf(available), profiles.getByGroupId(groupId).map { it.id })
        val members = profiles.getChainMembersForRefresh(groupId)
        assertEquals(setOf(missingA, available, missingB), members.map { it.id }.toSet())
        assertEquals("offline", members.single { it.id == missingB }.probeError)

        chain.replace(listOf(missingB, available))
        assertEquals(
            listOf(ChainEditorStep(missingB, "Missing B"), ChainEditorStep(available, null)),
            chain.getEditorStepsFlow().first(),
        )
        assertEquals(setOf(available, missingB), profiles.getIdsByGroupId(groupId).toSet())

        val orphan = profiles.insert(makeProfile(groupId, "Orphan").copy(protocolType = UNAVAILABLE_CHAIN_PROTOCOL))
        assertEquals(setOf(available, missingB, orphan), profiles.getIdsByGroupId(groupId).toSet())
        chain.deleteByProfileIds(emptySet())
        assertEquals(setOf(available, missingB), profiles.getIdsByGroupId(groupId).toSet())
        assertEquals(listOf(missingB, available), chain.getAll().map { it.profileId })

        chain.deleteByProfileIds(setOf(missingB))
        assertEquals(listOf(ChainEditorStep(available, null)), chain.getEditorStepsFlow().first())
        assertEquals(listOf(available), profiles.getIdsByGroupId(groupId))

        val missingC = profiles.insert(
            makeProfile(groupId, "Missing C").copy(protocolType = UNAVAILABLE_CHAIN_PROTOCOL),
        )
        chain.replace(listOf(available, missingC))
        chain.clear()
        assertEquals(emptyList<ChainEditorStep>(), chain.getEditorStepsFlow().first())
        assertEquals(listOf(available), profiles.getIdsByGroupId(groupId))
    }

    private fun makeProfile(groupId: Long, name: String): ProxyProfile =
        ProxyProfile(
            groupId = groupId,
            name = name,
            beanBlob = byteArrayOf(name.length.toByte()),
            protocolType = 0,
        )
}
