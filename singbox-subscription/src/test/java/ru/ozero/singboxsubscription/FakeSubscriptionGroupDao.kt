package ru.ozero.singboxsubscription

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import ru.ozero.singboxroom.dao.SubscriptionGroupDao
import ru.ozero.singboxroom.entity.SubscriptionGroup

class FakeSubscriptionGroupDao : SubscriptionGroupDao {
    val groups = mutableListOf<SubscriptionGroup>()
    val profileGroupIds = mutableListOf<Long>()
    private var nextId = 1L

    override suspend fun insert(group: SubscriptionGroup): Long {
        val id = if (group.id == 0L) {
            val maxExistingId = groups.maxOfOrNull { it.id } ?: 0L
            maxOf(nextId, maxExistingId + 1).also { nextId = it + 1 }
        } else {
            group.id.also { nextId = maxOf(nextId, it + 1) }
        }
        groups.removeAll { it.id == id }
        groups.add(group.copy(id = id))
        return id
    }

    override suspend fun getById(id: Long): SubscriptionGroup? =
        groups.firstOrNull { it.id == id }

    override fun getAllFlow(): Flow<List<SubscriptionGroup>> = flowOf(groups.toList())

    override suspend fun getAll(): List<SubscriptionGroup> = groups.toList()

    override suspend fun getAllForRefresh(): List<SubscriptionGroup> =
        groups.sortedWith(compareBy({ it.id in profileGroupIds }, { it.userOrder }, { it.id }))

    override suspend fun getByUrl(url: String): SubscriptionGroup? =
        groups.firstOrNull { it.subscriptionUrl == url }

    override suspend fun getBuiltins(): List<SubscriptionGroup> =
        groups.filter { it.isBuiltin }

    override suspend fun getProfileIdsByGroupId(groupId: Long): List<Long> =
        profileGroupIds.mapIndexedNotNull { index, id -> (index + 1L).takeIf { id == groupId } }

    override suspend fun update(group: SubscriptionGroup) {
        val index = groups.indexOfFirst { it.id == group.id }
        if (index >= 0) groups[index] = group
    }

    override suspend fun migrateBuiltinUrl(id: Long, oldUrl: String, newUrl: String, generation: Long): Int {
        if (groups.any { it.subscriptionUrl == newUrl }) return 0
        val index = groups.indexOfFirst {
            it.id == id &&
                it.isBuiltin &&
                it.subscriptionUrl == oldUrl &&
                it.refreshGeneration == generation &&
                generation < Long.MAX_VALUE
        }
        if (index < 0) return 0
        groups[index] = groups[index].copy(subscriptionUrl = newUrl, refreshGeneration = generation + 1)
        return 1
    }

    override suspend fun updateAllowInsecureTls(id: Long, enabled: Boolean) {
        val index = groups.indexOfFirst { it.id == id }
        if (index >= 0) groups[index] = groups[index].copy(allowInsecureTls = enabled)
    }

    override suspend fun tryBeginRefresh(id: Long, expectedGeneration: Long, attemptAt: Long): Int {
        val index = groups.indexOfFirst { it.id == id && it.refreshGeneration == expectedGeneration }
        if (index < 0) return 0
        groups[index] = groups[index].copy(
            lastAttemptAt = attemptAt,
            refreshGeneration = expectedGeneration + 1,
        )
        return 1
    }

    override suspend fun commitRefresh(
        id: Long,
        refreshGeneration: Long,
        lastUpdated: Long,
        lastAttemptAt: Long,
        lastRefreshErrorCode: String?,
        lastServerCount: Int,
        bytesUsed: Long,
        bytesRemaining: Long,
        expiryDate: Long,
    ): Int {
        val index = groups.indexOfFirst { it.id == id && it.refreshGeneration == refreshGeneration }
        if (index < 0) return 0
        groups[index] = groups[index].copy(
            lastUpdated = lastUpdated,
            lastAttemptAt = lastAttemptAt,
            lastRefreshErrorCode = lastRefreshErrorCode,
            lastServerCount = lastServerCount,
            bytesUsed = bytesUsed,
            bytesRemaining = bytesRemaining,
            expiryDate = expiryDate,
        )
        return 1
    }

    override suspend fun delete(group: SubscriptionGroup) {
        groups.removeAll { it.id == group.id }
    }

    override suspend fun deleteBuiltinGroupWithProfiles(group: SubscriptionGroup): List<Long>? {
        val deleted = super.deleteBuiltinGroupWithProfiles(group) ?: return null
        profileGroupIds.removeAll { it == group.id }
        return deleted
    }

    override suspend fun count(): Int = groups.size
}
