package ru.ozero.singboxroom.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow
import ru.ozero.singboxroom.entity.ProxyChainStep
import ru.ozero.singboxroom.entity.ProxyProfile

data class ChainEditorStep(val profileId: Long, val unavailableName: String?)

@Dao
interface ProxyChainDao {
    @Query(
        """
        SELECT s.profileId, CASE WHEN p.protocolType = $UNAVAILABLE_CHAIN_PROTOCOL THEN p.name END AS unavailableName
        FROM proxy_chain_steps s JOIN proxy_profiles p ON p.id = s.profileId
        ORDER BY s.userOrder, s.id
        """,
    )
    fun getEditorStepsFlow(): Flow<List<ChainEditorStep>>

    @Query("SELECT * FROM proxy_chain_steps ORDER BY userOrder ASC, id ASC")
    fun getAllFlow(): Flow<List<ProxyChainStep>>

    @Query("SELECT * FROM proxy_chain_steps ORDER BY userOrder ASC, id ASC")
    suspend fun getAll(): List<ProxyChainStep>

    @Query("DELETE FROM proxy_chain_steps")
    suspend fun deleteSteps()

    @Query("DELETE FROM proxy_chain_steps WHERE profileId IN (:profileIds)")
    suspend fun deleteStepsByProfileIds(profileIds: Set<Long>)

    @Query(
        """
        DELETE FROM proxy_profiles WHERE protocolType = $UNAVAILABLE_CHAIN_PROTOCOL
        AND id NOT IN (SELECT profileId FROM proxy_chain_steps)
        """,
    )
    suspend fun deleteUnusedReferences()

    @Transaction
    suspend fun clear() {
        deleteSteps()
        deleteUnusedReferences()
    }

    @Transaction
    suspend fun deleteByProfileIds(profileIds: Set<Long>) {
        deleteStepsByProfileIds(profileIds)
        deleteUnusedReferences()
    }

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(steps: List<ProxyChainStep>)

    @Transaction
    suspend fun replace(profileIds: List<Long>) {
        deleteSteps()
        insertAll(profileIds.mapIndexed { index, id -> ProxyChainStep(profileId = id, userOrder = index) })
        deleteUnusedReferences()
    }

    @Transaction
    suspend fun addIfCurrent(profile: ProxyProfile, profileDao: ProxyProfileDao) {
        val current = profileDao.getById(profile.id) ?: return
        if (current.groupId != profile.groupId ||
            current.protocolType != profile.protocolType ||
            !current.beanBlob.contentEquals(profile.beanBlob)
        ) {
            return
        }
        val profileIds = getAll().map { it.profileId }
        if (profile.id !in profileIds) replace(profileIds + profile.id)
    }
}
