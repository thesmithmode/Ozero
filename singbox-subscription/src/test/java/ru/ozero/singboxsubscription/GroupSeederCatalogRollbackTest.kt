package ru.ozero.singboxsubscription

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.singboxroom.entity.SubscriptionGroup

class GroupSeederCatalogRollbackTest {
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
