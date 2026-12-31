package ru.ozero.singboxsubscription

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.singboxroom.dao.SubscriptionGroupDao
import ru.ozero.singboxroom.entity.SubscriptionGroup

class GroupSeederPresetSyncTest {
    @Test
    fun `existing builtin with retained url adopts current preset metadata`() = runBlocking {
        val dao = FakeSubscriptionGroupDao()
        dao.groups += SubscriptionGroup(
            id = 7L,
            name = "Zieng WL Universal",
            subscriptionUrl = ZENG2_URL,
            isBuiltin = true,
            autoUpdate = false,
            userOrder = 12,
        )

        GroupSeeder(dao).seedPresets(listOf(GroupSeeder.PresetGroup("zeng2", ZENG2_URL)))

        val group = dao.groups.single()
        assertEquals(7L, group.id)
        assertEquals("zeng2", group.name)
        assertEquals(0, group.userOrder)
        assertEquals(false, group.autoUpdate)
    }

    @Test
    fun `renaming a preset does not overwrite a refresh committed after the catalog lookup`() = runBlocking {
        val original = SubscriptionGroup(
            id = 7L,
            name = "Previous name",
            subscriptionUrl = ZENG2_URL,
            isBuiltin = true,
            userOrder = 5,
        )
        val refreshed = original.copy(
            refreshGeneration = 1,
            lastAttemptAt = 101L,
            lastUpdated = 102L,
            lastServerCount = 3,
            bytesUsed = 123L,
            bytesRemaining = 456L,
        )
        val dao = FakeSubscriptionGroupDao().apply { groups.add(original) }
        val racing = object : SubscriptionGroupDao by dao {
            override suspend fun getByUrl(url: String): SubscriptionGroup? {
                val snapshot = dao.getByUrl(url)
                dao.update(refreshed)
                return snapshot
            }
        }

        GroupSeeder(racing).seedPresets(listOf(GroupSeeder.PresetGroup("New name", ZENG2_URL)))

        assertEquals(refreshed.copy(name = "New name", userOrder = 0), dao.groups.single())
    }

    @Test
    fun `a stale catalog lookup cannot rename an already migrated source`() = runBlocking {
        val original = SubscriptionGroup(
            id = 7L,
            name = "Current name",
            subscriptionUrl = ZENG2_URL,
            isBuiltin = true,
            userOrder = 5,
        )
        val migrated = original.copy(subscriptionUrl = "https://new.example/sub", refreshGeneration = 1)
        val dao = FakeSubscriptionGroupDao().apply { groups.add(original) }
        val racing = object : SubscriptionGroupDao by dao {
            override suspend fun getByUrl(url: String): SubscriptionGroup? {
                val snapshot = dao.getByUrl(url)
                dao.update(migrated)
                return snapshot
            }
        }

        GroupSeeder(racing).seedPresets(listOf(GroupSeeder.PresetGroup("Stale name", ZENG2_URL)))

        assertEquals(migrated, dao.groups.single())
    }

    @Test
    fun `user group sharing preset url keeps user metadata`() = runBlocking {
        val dao = FakeSubscriptionGroupDao()
        dao.groups += SubscriptionGroup(
            id = 9L,
            name = "My custom name",
            subscriptionUrl = ZENG2_URL,
            isBuiltin = false,
            autoUpdate = false,
            userOrder = 5,
        )

        GroupSeeder(dao).seedPresets(listOf(GroupSeeder.PresetGroup("zeng2", ZENG2_URL)))

        val group = dao.groups.single()
        assertEquals("My custom name", group.name)
        assertEquals(5, group.userOrder)
        assertTrue(!group.autoUpdate)
    }

    private companion object {
        const val ZENG2_URL = "https://raw.githubusercontent.com/zieng2/wl/main/vless_universal.txt"
    }
}
