package ru.ozero.singboxroom.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import ru.ozero.singboxroom.entity.RestoreCommit

@Dao
interface RestoreCommitDao {
    @Query("SELECT token FROM restore_commit WHERE slot = 1")
    suspend fun latest(): String?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun record(value: RestoreCommit)
}
