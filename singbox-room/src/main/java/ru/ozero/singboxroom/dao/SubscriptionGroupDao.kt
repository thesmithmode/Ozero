package ru.ozero.singboxroom.dao

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import kotlinx.coroutines.flow.Flow
import ru.ozero.singboxroom.entity.SubscriptionGroup

interface SubscriptionGroupInsertDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(group: SubscriptionGroup): Long

    @Transaction
    suspend fun insertWithProfiles(group: SubscriptionGroup, insertProfiles: suspend (Long) -> Unit) {
        insertProfiles(insert(group))
    }
}

@Dao
interface SubscriptionGroupDao : SubscriptionGroupInsertDao {
    @Transaction
    suspend fun insertBuiltinIfAbsent(group: SubscriptionGroup): Long? =
        insertBuiltinIfAbsentChecked(group) { getByUrl(group.subscriptionUrl) != null }

    @Transaction
    suspend fun insertBuiltinIfAbsentChecked(
        group: SubscriptionGroup,
        destinationOccupied: suspend () -> Boolean,
    ): Long? {
        require(group.isBuiltin)
        return if (destinationOccupied()) null else insert(group)
    }

    @Query("SELECT * FROM subscription_groups WHERE id = :id")
    suspend fun getById(id: Long): SubscriptionGroup?

    @Query("SELECT * FROM subscription_groups ORDER BY userOrder ASC, id ASC")
    fun getAllFlow(): Flow<List<SubscriptionGroup>>

    @Query("SELECT * FROM subscription_groups ORDER BY userOrder ASC, id ASC")
    suspend fun getAll(): List<SubscriptionGroup>

    @Query(
        """
        SELECT * FROM subscription_groups
        ORDER BY EXISTS (SELECT 1 FROM proxy_profiles WHERE groupId = subscription_groups.id
                         AND protocolType != $UNAVAILABLE_CHAIN_PROTOCOL), userOrder, id
        """,
    )
    suspend fun getAllForRefresh(): List<SubscriptionGroup>

    @Query("SELECT * FROM subscription_groups WHERE subscriptionUrl = :url LIMIT 1")
    suspend fun getByUrl(url: String): SubscriptionGroup?

    @Query("SELECT * FROM subscription_groups WHERE isBuiltin = 1 ORDER BY userOrder ASC, id ASC")
    suspend fun getBuiltins(): List<SubscriptionGroup>

    @Query("SELECT id FROM proxy_profiles WHERE groupId = :groupId")
    suspend fun getProfileIdsByGroupId(groupId: Long): List<Long>

    @Update
    suspend fun update(group: SubscriptionGroup)

    @Transaction
    suspend fun updateBuiltinPresentation(id: Long, expectedUrl: String, name: String, userOrder: Int) {
        val current = getById(id) ?: return
        if (!current.isBuiltin || current.subscriptionUrl != expectedUrl) return
        val updated = current.copy(name = name, userOrder = userOrder)
        if (updated != current) update(updated)
    }

    @Transaction
    suspend fun migrateBuiltinUrl(id: Long, oldUrl: String, newUrl: String, generation: Long): Int {
        return migrateBuiltinUrlChecked(id, oldUrl, newUrl, generation) { getByUrl(newUrl) != null }
    }

    @Transaction
    suspend fun migrateBuiltinUrlChecked(
        id: Long, oldUrl: String, newUrl: String, generation: Long,
        destinationOccupied: suspend () -> Boolean,
    ): Int {
        val group = getById(id) ?: return 0
        if (!group.isBuiltin || group.subscriptionUrl != oldUrl) return 0
        if (group.refreshGeneration != generation || generation == Long.MAX_VALUE) return 0
        if (destinationOccupied()) return 0
        update(group.copy(subscriptionUrl = newUrl, refreshGeneration = generation + 1))
        return 1
    }

    @Query("UPDATE subscription_groups SET allowInsecureTls = :enabled WHERE id = :id")
    suspend fun updateAllowInsecureTls(id: Long, enabled: Boolean)

    @Query(
        """
        UPDATE subscription_groups
        SET lastAttemptAt = :attemptAt, refreshGeneration = refreshGeneration + 1
        WHERE id = :id AND refreshGeneration = :expectedGeneration
        """,
    )
    suspend fun tryBeginRefresh(id: Long, expectedGeneration: Long, attemptAt: Long): Int

    @Query(
        """
        UPDATE subscription_groups
        SET lastUpdated = :lastUpdated,
            lastAttemptAt = :lastAttemptAt,
            lastRefreshErrorCode = :lastRefreshErrorCode,
            lastServerCount = :lastServerCount,
            bytesUsed = :bytesUsed,
            bytesRemaining = :bytesRemaining,
            expiryDate = :expiryDate
        WHERE id = :id AND refreshGeneration = :refreshGeneration
        """,
    )
    suspend fun commitRefresh(
        id: Long,
        refreshGeneration: Long,
        lastUpdated: Long,
        lastAttemptAt: Long,
        lastRefreshErrorCode: String?,
        lastServerCount: Int,
        bytesUsed: Long,
        bytesRemaining: Long,
        expiryDate: Long,
    ): Int

    @Delete
    suspend fun delete(group: SubscriptionGroup)

    /** Null means the expected builtin was not deleted; an empty list means it had no profiles. */
    @Transaction
    suspend fun deleteBuiltinGroupWithProfiles(group: SubscriptionGroup): List<Long>? {
        if (!group.isBuiltin) return null
        val current = getById(group.id) ?: return null
        if (!current.isBuiltin || current.subscriptionUrl != group.subscriptionUrl) return null
        val deletedProfiles = getProfileIdsByGroupId(current.id)
        delete(current)
        return deletedProfiles
    }

    @Query("SELECT COUNT(*) FROM subscription_groups")
    suspend fun count(): Int
}
