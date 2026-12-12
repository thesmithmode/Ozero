package ru.ozero.singboxsubscription

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import ru.ozero.singboxroom.dao.SubscriptionGroupDao
import ru.ozero.singboxroom.entity.SubscriptionGroup
import kotlin.test.assertTrue

class GroupSeederBranchMatrixTest {
    @Test
    fun `stale preset without profiles skips callback and unchanged active preset skips update`() = runBlocking {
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
        coEvery { dao.getProfileIdsByGroupId(stale.id) } returns emptyList()
        coEvery { dao.deleteBuiltinGroupWithProfiles(stale) } returns Unit
        coEvery { dao.getByUrl(active.subscriptionUrl) } returns active
        coEvery { dao.update(any()) } returns Unit
        var notified = false
        val seeder = GroupSeeder(dao) { notified = true }

        seeder.seedPresets(listOf(GroupSeeder.PresetGroup(active.name, active.subscriptionUrl)))

        coVerify(exactly = 1) { dao.deleteBuiltinGroupWithProfiles(stale) }
        coVerify(exactly = 0) { dao.update(any()) }
        assertTrue(!notified)
    }
}
