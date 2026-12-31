package ru.ozero.corestorage.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import ru.ozero.corestorage.entity.AppSplitRule

@Dao
interface AppSplitRuleDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(rule: AppSplitRule)

    @Query("SELECT * FROM app_split_rules")
    fun observeAll(): Flow<List<AppSplitRule>>

    @Query("SELECT * FROM app_split_rules WHERE isExcluded = :isExcluded")
    suspend fun getForMode(isExcluded: Boolean): List<AppSplitRule>

    @Query("DELETE FROM app_split_rules WHERE packageName = :packageName")
    suspend fun delete(packageName: String)

    @Query("DELETE FROM app_split_rules WHERE isExcluded = :isExcluded AND packageName IN (:packageNames)")
    suspend fun deleteForModeAndPackages(isExcluded: Boolean, packageNames: List<String>)

    @Transaction
    suspend fun deleteModeSnapshot(isExcluded: Boolean, packageNames: List<String>) {
        packageNames.chunked(MAX_DELETE_PACKAGE_IDS).forEach { deleteForModeAndPackages(isExcluded, it) }
    }

    @Transaction
    suspend fun clearModeSnapshot(isExcluded: Boolean, canDelete: () -> Boolean = { true }) {
        val selected = try {
            getForMode(isExcluded).map { it.packageName }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return
        }
        if (canDelete()) deleteModeSnapshot(isExcluded, selected)
    }

    @Query("DELETE FROM app_split_rules")
    suspend fun deleteAll()

    @Transaction
    suspend fun replaceAll(rules: List<AppSplitRule>) {
        deleteAll()
        rules.forEach { upsert(it) }
    }
}

// SQLite's 999-bind limit leaves one slot for isExcluded.
private const val MAX_DELETE_PACKAGE_IDS = 998
