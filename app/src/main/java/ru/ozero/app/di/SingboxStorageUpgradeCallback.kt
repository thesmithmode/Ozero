package ru.ozero.app.di

import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase

/** Runs before Room exposes the database; a failure rolls the entire upgrade back. */
internal class SingboxStorageUpgradeCallback(
    private val cipher: ProfileBlobCipher = KeystoreProfileBlobCipher,
) : RoomDatabase.Callback() {
    override fun onOpen(db: SupportSQLiteDatabase) {
        upgradeSingboxStorage(db, cipher)
    }
}
