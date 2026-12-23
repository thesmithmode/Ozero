package ru.ozero.singboxroom.entity

import androidx.room.Entity
import androidx.room.PrimaryKey

/** Committed in the same SQLite transaction as restored groups and chains; never stores profile credentials. */
@Entity(tableName = "restore_commit")
data class RestoreCommit(
    val token: String,
    @PrimaryKey val slot: Int = 1,
)
