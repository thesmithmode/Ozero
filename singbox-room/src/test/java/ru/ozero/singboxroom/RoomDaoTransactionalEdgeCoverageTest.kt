package ru.ozero.singboxroom

import androidx.room.Room
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
class RoomDaoTransactionalEdgeCoverageTest {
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
    fun `replaceForGroupAndReturnRemovedIds replaces group when refresh contains only new profiles`() = runBlocking {
        val groupId = db.subscriptionGroupDao().insert(SubscriptionGroup(name = "Remote"))
        val dao = db.proxyProfileDao()
        val oldIds = listOf(
            dao.insert(profile(groupId, "Old A")),
            dao.insert(profile(groupId, "Old B")),
        ).toSet()

        val removed = dao.replaceForGroupAndReturnRemovedIds(
            groupId,
            listOf(profile(groupId, "New")),
        )

        assertEquals(oldIds, removed)
        val result = dao.getByGroupId(groupId)
        assertEquals(listOf("New"), result.map { it.name })
        assertNotEquals(0L, result.single().id)
    }

    @Test
    fun `replaceForGroupAndReturnRemovedIds updates retained rows and inserts new rows together`() = runBlocking {
        val groupId = db.subscriptionGroupDao().insert(SubscriptionGroup(name = "Remote"))
        val dao = db.proxyProfileDao()
        val retainedId = dao.insert(profile(groupId, "Before"))
        val removedId = dao.insert(profile(groupId, "Removed"))

        val removed = dao.replaceForGroupAndReturnRemovedIds(
            groupId,
            listOf(
                profile(groupId, "After", id = retainedId),
                profile(groupId, "Added"),
            ),
        )

        assertEquals(setOf(removedId), removed)
        val profiles = dao.getByGroupId(groupId)
        assertEquals(listOf("After", "Added"), profiles.map { it.name })
        assertEquals(retainedId, profiles.first().id)
        assertNotEquals(0L, profiles.last().id)
    }

    @Test
    fun `replaceForGroup updates a conflicting stable id without deleting its chain steps`() = runBlocking {
        val groups = db.subscriptionGroupDao()
        val profiles = db.proxyProfileDao()
        val chain = db.proxyChainDao()
        val targetGroup = groups.insert(SubscriptionGroup(name = "Target"))
        val otherGroup = groups.insert(SubscriptionGroup(name = "Other"))
        val retainedId = profiles.insert(profile(targetGroup, "Retained"))
        val removedId = profiles.insert(profile(targetGroup, "Removed"))
        val conflictingId = profiles.insert(profile(otherGroup, "Original"))
        chain.replace(listOf(retainedId, removedId, conflictingId))

        val removed = profiles.replaceForGroupAndReturnRemovedIds(
            targetGroup,
            listOf(
                profile(targetGroup, "Retained updated", retainedId),
                profile(targetGroup, "Moved", conflictingId),
                profile(targetGroup, "New"),
            ),
        )

        assertEquals(setOf(removedId), removed)
        assertEquals("Moved", profiles.getById(conflictingId)?.name)
        assertEquals(targetGroup, profiles.getById(conflictingId)?.groupId)
        assertTrue(profiles.getByGroupId(otherGroup).isEmpty())
        assertEquals(
            setOf("Retained updated", "Moved", "New"),
            profiles.getByGroupId(targetGroup).map { it.name }.toSet(),
        )
        assertEquals(listOf(retainedId, conflictingId), chain.getAll().map { it.profileId })
    }

    @Test
    fun `deleteBuiltinGroupWithProfiles deletes only builtins and cascades profiles`() = runBlocking {
        val groups = db.subscriptionGroupDao()
        val profiles = db.proxyProfileDao()
        val builtinId = groups.insert(SubscriptionGroup(name = "Builtin", isBuiltin = true))
        val customId = groups.insert(SubscriptionGroup(name = "Custom", isBuiltin = false))
        val builtinProfile = profiles.insert(profile(builtinId, "Builtin profile"))
        profiles.insert(profile(customId, "Custom profile"))

        assertEquals(null, groups.deleteBuiltinGroupWithProfiles(groups.getById(customId)!!))

        assertEquals(2, groups.count())
        assertEquals(1, profiles.countByGroupId(builtinId))

        val snapshot = groups.getById(builtinId)!!
        assertEquals(listOf(builtinProfile), groups.deleteBuiltinGroupWithProfiles(snapshot))
        assertEquals(null, groups.deleteBuiltinGroupWithProfiles(snapshot))

        assertEquals(1, groups.count())
        assertEquals(0, profiles.countByGroupId(builtinId))
        assertEquals(1, profiles.countByGroupId(customId))
        assertTrue(groups.getById(customId) != null)
        assertFalse(groups.getById(builtinId) != null)
    }

    @Test
    fun `deleting a stale catalog snapshot preserves a builtin moved to another URL`() = runBlocking {
        val groups = db.subscriptionGroupDao()
        val id = groups.insert(
            SubscriptionGroup(name = "Builtin", subscriptionUrl = "https://old.example", isBuiltin = true),
        )
        val old = groups.getById(id)!!
        val moved = old.copy(subscriptionUrl = "https://new.example")
        groups.update(moved)

        assertEquals(null, groups.deleteBuiltinGroupWithProfiles(old))
        assertEquals(moved, groups.getById(id))

        val manual = moved.copy(isBuiltin = false)
        groups.update(manual)
        assertEquals(null, groups.deleteBuiltinGroupWithProfiles(moved))
        assertEquals(manual, groups.getById(id))

        groups.update(moved)
        assertEquals(emptyList<Long>(), groups.deleteBuiltinGroupWithProfiles(moved))
    }

    @Test
    fun `failed local import commits neither its new group nor its first profile`() = runBlocking {
        val groups = db.subscriptionGroupDao()
        val profiles = db.proxyProfileDao()
        val existing = groups.insert(SubscriptionGroup(name = "Existing"))
        profiles.insert(profile(existing, "Unchanged"))
        var imported = -1L
        val failure = runCatching {
            groups.insertWithProfiles(SubscriptionGroup(name = "Import")) { id ->
                imported = id
                profiles.insert(profile(id, "Partial"))
                error("fixture: provider or storage failure")
            }
        }.exceptionOrNull()
        assertEquals("fixture: provider or storage failure", failure?.message)
        assertTrue(imported > 0)
        assertEquals(listOf("Existing"), groups.getAll().map { it.name })
        assertEquals(0, profiles.countByGroupId(imported))
        assertEquals(listOf("Unchanged"), profiles.getByGroupId(existing).map { it.name })
    }

    private fun profile(groupId: Long, name: String, id: Long = 0L) =
        ProxyProfile(
            id = id,
            groupId = groupId,
            name = name,
            beanBlob = name.encodeToByteArray(),
            protocolType = 1,
        )
}
