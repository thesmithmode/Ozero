package ru.ozero.singboxsubscription

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.singboxroom.entity.SubscriptionGroup

class GroupSeederCatalogRollbackTest {
    @Test
    fun `automatic first start seeds only supplied sources without inventing profiles`() = runBlocking {
        val dao = FakeSubscriptionGroupDao()
        val seeder = GroupSeeder(dao)
        seeder.seedPresetsAutomatically(emptyList())
        assertEquals(emptyList<SubscriptionGroup>(), dao.groups)
        assertEquals(emptyList<Long>(), dao.profileGroupIds)

        val preset = GroupSeeder.PresetGroup("Allowed", "https://allowed.example/sub")
        seeder.seedPresetsAutomatically(listOf(preset))
        assertEquals(listOf(preset.url), dao.groups.map { it.subscriptionUrl })
        assertEquals(emptyList<Long>(), dao.profileGroupIds)
    }

    @Test
    fun `automatic startup retains builtin group and profiles absent from bundled catalog`() = runBlocking {
        val dao = FakeSubscriptionGroupDao()
        val id = dao.insert(
            SubscriptionGroup(name = "Current", subscriptionUrl = "https://new.example/sub", isBuiltin = true),
        )
        val original = requireNotNull(dao.getById(id))
        dao.profileGroupIds.add(id)

        GroupSeeder(dao).seedPresetsAutomatically(emptyList())

        assertEquals(listOf(original), dao.groups)
        assertEquals(listOf(id), dao.profileGroupIds)
    }
}
