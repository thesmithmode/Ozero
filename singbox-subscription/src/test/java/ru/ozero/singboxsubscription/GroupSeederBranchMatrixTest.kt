package ru.ozero.singboxsubscription

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import ru.ozero.singboxroom.dao.SubscriptionGroupDao
import ru.ozero.singboxroom.entity.SubscriptionGroup
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class GroupSeederBranchMatrixTest {
    @Test
    fun `stale preset without profiles reports deleted group and unchanged active preset skips update`() = runBlocking {
        val stale = SubscriptionGroup(
            id = 1L,
            name = "Removed preset",
            subscriptionUrl = "https://removed.example/sub",
            isBuiltin = true,
        )
        val active = SubscriptionGroup(
            id = 2L,
            name = "Active preset",
            subscriptionUrl = "https://active.example/sub",
            isBuiltin = true,
            autoUpdate = true,
            userOrder = 0,
        )
        val dao = mockk<SubscriptionGroupDao>()
        coEvery { dao.getBuiltins() } returns listOf(stale, active)
        coEvery { dao.deleteBuiltinGroupWithProfiles(stale) } returns emptyList()
        coEvery { dao.getByUrl(active.subscriptionUrl) } returns active
        coEvery { dao.update(any()) } returns Unit
        val deleted = mutableListOf<Pair<Long, List<Long>>>()
        val seeder = GroupSeeder(dao) { groupId, rows -> deleted += groupId to rows }

        seeder.seedPresets(listOf(GroupSeeder.PresetGroup(active.name, active.subscriptionUrl)))

        coVerify(exactly = 1) { dao.deleteBuiltinGroupWithProfiles(stale) }
        coVerify(exactly = 0) { dao.update(any()) }
        assertEquals(listOf(stale.id to emptyList<Long>()), deleted)
    }

    @Test
    fun `a stale scan that no longer deletes a builtin must not report it as deleted`() = runBlocking {
        val stale = SubscriptionGroup(id = 1L, name = "Old", subscriptionUrl = "https://old.example", isBuiltin = true)
        val dao = mockk<SubscriptionGroupDao>()
        coEvery { dao.getBuiltins() } returns listOf(stale)
        coEvery { dao.deleteBuiltinGroupWithProfiles(stale) } returns null
        var notified = false

        GroupSeeder(dao) { _, _ -> notified = true }.seedPresets(emptyList())

        coVerify(exactly = 1) { dao.deleteBuiltinGroupWithProfiles(stale) }
        assertTrue(!notified)
    }

    @Test
    fun `preset leaves a legacy mirror intact when its generation cannot advance`() = runBlocking {
        val old = SubscriptionGroup(
            id = 8L,
            name = "Old mirror",
            subscriptionUrl = "https://old.example/sub",
            isBuiltin = true,
            refreshGeneration = Long.MAX_VALUE,
        )
        val dao = FakeSubscriptionGroupDao().apply { groups.add(old) }
        val preset = GroupSeeder.PresetGroup(
            name = "New mirror",
            url = "https://new.example/sub",
            provider = "example",
            id = "mirror",
            previousUrls = listOf(old.subscriptionUrl),
        )

        GroupSeeder(dao).seedPresets(listOf(preset))

        assertEquals(listOf(old), dao.groups)
    }

    @Test
    fun `concurrent manual insertion owns the preset URL without changing its metadata`() = runBlocking {
        val existing = SubscriptionGroup(
            id = 7L,
            name = "My group",
            subscriptionUrl = "https://mirror.example/sub",
            userOrder = 5,
        )
        val dao = FakeSubscriptionGroupDao()
        val racing = object : SubscriptionGroupDao by dao {
            override suspend fun insertBuiltinIfAbsent(group: SubscriptionGroup): Long? {
                assertEquals(existing.subscriptionUrl, group.subscriptionUrl)
                dao.insert(existing)
                return null
            }
        }

        GroupSeeder(racing).seedPresets(
            listOf(GroupSeeder.PresetGroup("Catalog label", existing.subscriptionUrl, provider = "example")),
        )

        assertEquals(listOf(existing), dao.groups)
    }
}
