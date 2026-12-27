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

internal fun upgradeSingboxStorage(
    db: SupportSQLiteDatabase,
    cipher: ProfileBlobCipher = KeystoreProfileBlobCipher,
) {
    val blobs = ProfileBlobStorage(cipher)
    val urls = SubscriptionUrlStorage(cipher)
    db.beginTransaction()
    try {
        db.query("SELECT id, beanBlob FROM proxy_profiles").use { rows ->
            while (rows.moveToNext()) {
                val bytes = rows.getBlob(1)
                if (!blobs.isSealed(bytes)) {
                    db.execSQL("UPDATE proxy_profiles SET beanBlob = ? WHERE id = ?", arrayOf(blobs.seal(bytes), rows.getLong(0)))
                }
            }
        }
        db.query("SELECT id, subscriptionUrl FROM subscription_groups").use { rows ->
            while (rows.moveToNext()) {
                val value = rows.getString(1)
                if (value.isNotEmpty() && !urls.isSealed(value)) {
                    db.execSQL("UPDATE subscription_groups SET subscriptionUrl = ? WHERE id = ?", arrayOf(urls.seal(value), rows.getLong(0)))
                }
            }
        }
        db.setTransactionSuccessful()
    } finally {
        db.endTransaction()
    }
}
