package ru.ozero.singboxsubscription

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import ru.ozero.singboxroom.dao.SubscriptionGroupDao
import ru.ozero.singboxroom.entity.SubscriptionGroup
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class GroupSeederMirrorRecoveryTest {
    @Test
    fun `failed mirror migration preserves group and history until retry succeeds`() = runBlocking {
        val oldUrl = "https://old.example/sub"
        val newUrl = "https://new.example/sub"
        val key = "builtin:provider:one"
        val preset = GroupSeeder.PresetGroup("New", newUrl, "provider", "one", listOf(oldUrl))
        val dao = FakeSubscriptionGroupDao()
        val id = dao.insert(
            SubscriptionGroup(name = "Old", subscriptionUrl = oldUrl, isBuiltin = true, autoUpdate = false),
        )
        val original = requireNotNull(dao.getById(id))
        dao.profileGroupIds.add(id)
        val saved = mutableSetOf<String>()
        val history = object : PresetSeedHistory {
            override fun keyFor(url: String): String? = key.takeIf { url == oldUrl || url == newUrl }
            override suspend fun keys(): Set<String> = saved.toSet()
            override suspend fun remember(key: String) {
                saved += key
            }
        }
        var failMigration = true
        val guarded = object : SubscriptionGroupDao by dao {
            override suspend fun migrateBuiltinUrl(id: Long, oldUrl: String, newUrl: String, generation: Long): Int =
                if (failMigration) 0 else dao.migrateBuiltinUrl(id, oldUrl, newUrl, generation)
        }
        val seeder = GroupSeeder(guarded, history)

        seeder.seedPresetsAutomatically(listOf(preset))
        assertEquals(listOf(original), dao.groups)
        assertEquals(listOf(id), dao.profileGroupIds)
        assertTrue(saved.isEmpty())

        failMigration = false
        seeder.seedPresetsAutomatically(listOf(preset))
        assertEquals(original.copy(subscriptionUrl = newUrl, refreshGeneration = 1), dao.getById(id))
        assertEquals(listOf(id), dao.profileGroupIds)
        assertEquals(setOf(key), saved)
    }

    @Test
    fun `manual group at previous mirror is never migrated or replaced`() = runBlocking {
        val oldUrl = "https://old.example/sub"
        val newUrl = "https://new.example/sub"
        val dao = FakeSubscriptionGroupDao()
        val id = dao.insert(SubscriptionGroup(name = "Personal", subscriptionUrl = oldUrl, autoUpdate = false))
        val original = requireNotNull(dao.getById(id))
        val preset = GroupSeeder.PresetGroup("Preset", newUrl, "provider", "one", listOf(oldUrl))

        GroupSeeder(dao).seedPresetsAutomatically(listOf(preset))

        assertEquals(listOf(original), dao.groups)
    }

    @Test
    fun `stale deletion without history leaves missing changed and replaced groups untouched`() = runBlocking {
        val dao = FakeSubscriptionGroupDao()
        val seeder = GroupSeeder(dao)
        val old = SubscriptionGroup(id = 1, name = "Old", subscriptionUrl = "https://old.example/sub", isBuiltin = true)
        var cleanups = 0
        seeder.deleteGroup(old) { cleanups++ }
        dao.insert(old.copy(subscriptionUrl = "https://new.example/sub"))
        seeder.deleteGroup(old) { cleanups++ }
        val manual = old.copy(isBuiltin = false)
        dao.update(manual)
        seeder.deleteGroup(old) { cleanups++ }

        assertEquals(0, cleanups)
        assertEquals(listOf(manual), dao.groups)
    }
}
