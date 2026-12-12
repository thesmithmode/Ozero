package ru.ozero.corestorage.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow
import ru.ozero.corestorage.entity.ServerEntity

@Dao
interface ServerDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(server: ServerEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(servers: List<ServerEntity>)

    @Transaction
    suspend fun upsertPair(entry: ServerEntity, exit: ServerEntity) {
        upsert(entry)
        upsert(exit)
    }

    @Transaction
    suspend fun updateSelectedPair(entryId: String, exitId: String, clear: Boolean) {
        if (entryId == exitId) return
        val entry = findById(entryId) ?: return
        val exit = findById(exitId) ?: return
        if (clear) {
            if (entry.pairId != exitId || exit.pairId != entryId) return
            upsertPair(entry.copy(pairId = null), exit.copy(pairId = null))
            return
        }
        if (entry.protocol != "vless" || exit.protocol != "vless") return
        for (server in listOf(entry, exit)) {
            val oldId = server.pairId ?: continue
            if (oldId == entryId || oldId == exitId) continue
            val old = findById(oldId) ?: continue
            if (old.pairId == server.id) upsert(old.copy(pairId = null))
        }
        upsertPair(entry.copy(role = "entry", pairId = exitId), exit.copy(role = "exit", pairId = entryId))
    }

    @Query("SELECT * FROM servers ORDER BY priority ASC, lastCheckedAt DESC")
    fun observeAll(): Flow<List<ServerEntity>>

    @Query("SELECT * FROM servers WHERE isAlive = 1 ORDER BY priority ASC, lastCheckedAt DESC")
    suspend fun getLiveServers(): List<ServerEntity>

    @Query("SELECT * FROM servers ORDER BY priority ASC, lastCheckedAt DESC")
    suspend fun getAllServers(): List<ServerEntity>

    @Query("SELECT * FROM servers WHERE id = :id LIMIT 1")
    suspend fun findById(id: String): ServerEntity?

    @Query("DELETE FROM servers WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("DELETE FROM servers")
    suspend fun deleteAll()

    @Query("UPDATE servers SET isAlive = :alive, lastCheckedAt = :ts WHERE id = :id")
    suspend fun setAlive(id: String, alive: Boolean, ts: Long)
}
