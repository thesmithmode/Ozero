package ru.ozero.singboxroom

import androidx.room.Room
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
import ru.ozero.singboxroom.entity.ProxyProfile
import ru.ozero.singboxroom.entity.SubscriptionGroup

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class DaoDefaultMethodsEdgeTest {
    private lateinit var db: SingboxDatabase

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(), SingboxDatabase::class.java,
        ).allowMainThreadQueries().build()
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun `addIfCurrent rejects missing and stale profiles and preserves existing order`() = runBlocking {
        val groups = db.subscriptionGroupDao()
        val profiles = db.proxyProfileDao()
        val chain = db.proxyChainDao()
        val group = groups.insert(SubscriptionGroup(name = "Group"))
        val otherGroup = groups.insert(SubscriptionGroup(name = "Other"))
        val firstId = profiles.insert(
            ProxyProfile(groupId = group, name = "First", beanBlob = byteArrayOf(1), protocolType = 1),
        )
        val secondId = profiles.insert(
            ProxyProfile(groupId = group, name = "Second", beanBlob = byteArrayOf(2), protocolType = 2),
        )
        val first = requireNotNull(profiles.getById(firstId))
        val second = requireNotNull(profiles.getById(secondId))

        chain.addIfCurrent(first.copy(id = -1), profiles)
        chain.addIfCurrent(first.copy(groupId = otherGroup), profiles)
        chain.addIfCurrent(first.copy(protocolType = 2), profiles)
        chain.addIfCurrent(first.copy(beanBlob = byteArrayOf()), profiles)
        assertTrue(chain.getAll().isEmpty())

        chain.addIfCurrent(first.copy(beanBlob = byteArrayOf(1), name = "Old name"), profiles)
        val initial = chain.getAll()
        assertEquals(listOf(firstId), initial.map { it.profileId })
        chain.addIfCurrent(first, profiles)
        assertEquals(initial, chain.getAll())
        chain.addIfCurrent(second, profiles)
        assertEquals(listOf(firstId, secondId), chain.getAll().map { it.profileId })
        assertEquals(listOf(0, 1), chain.getAll().map { it.userOrder })
        chain.replace(emptyList())
        assertTrue(chain.getAll().isEmpty())
    }

    @Test
    fun `builtin insertion rejects manual group and migration prevents generation overflow`() = runBlocking {
        val groups = db.subscriptionGroupDao()
        var checked = false
        val error = runCatching {
            groups.insertBuiltinIfAbsentChecked(SubscriptionGroup(name = "Manual")) {
                checked = true
                false
            }
        }.exceptionOrNull()
        assertTrue(error is IllegalArgumentException)
        assertEquals(false, checked)
        assertEquals(0, groups.count())

        val builtin = SubscriptionGroup(
            name = "Builtin", subscriptionUrl = "old", isBuiltin = true, refreshGeneration = Long.MAX_VALUE,
        )
        val id = groups.insert(builtin)
        val migrated = groups.migrateBuiltinUrlChecked(id, "old", "new", Long.MAX_VALUE) {
            checked = true
            false
        }
        assertEquals(0, migrated)
        assertEquals(false, checked)
        assertEquals(builtin.copy(id = id), groups.getById(id))
        assertNull(groups.getByUrl("new"))
    }
}
