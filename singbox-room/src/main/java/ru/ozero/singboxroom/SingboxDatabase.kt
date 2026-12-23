package ru.ozero.singboxroom

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import ru.ozero.singboxroom.dao.ProxyChainDao
import ru.ozero.singboxroom.dao.ProxyProfileDao
import ru.ozero.singboxroom.dao.RestoreCommitDao
import ru.ozero.singboxroom.dao.SubscriptionGroupDao
import ru.ozero.singboxroom.entity.ProxyChainStep
import ru.ozero.singboxroom.entity.ProxyProfile
import ru.ozero.singboxroom.entity.RestoreCommit
import ru.ozero.singboxroom.entity.SubscriptionGroup

@Database(
    entities = [SubscriptionGroup::class, ProxyProfile::class, ProxyChainStep::class, RestoreCommit::class],
    version = 7,
    exportSchema = true,
)
abstract class SingboxDatabase : RoomDatabase() {
    abstract fun subscriptionGroupDao(): SubscriptionGroupDao
    abstract fun proxyProfileDao(): ProxyProfileDao
    abstract fun proxyChainDao(): ProxyChainDao
    abstract fun restoreCommitDao(): RestoreCommitDao

    companion object {
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `proxy_chain_steps` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `profileId` INTEGER NOT NULL,
                        `userOrder` INTEGER NOT NULL,
                        FOREIGN KEY(`profileId`) REFERENCES `proxy_profiles`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_proxy_chain_steps_profileId` " +
                        "ON `proxy_chain_steps` (`profileId`)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_proxy_chain_steps_userOrder` " +
                        "ON `proxy_chain_steps` (`userOrder`)",
                )
            }
        }

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `proxy_profiles` ADD COLUMN `probeError` TEXT")
                db.execSQL("ALTER TABLE `proxy_profiles` ADD COLUMN `lastProbeAt` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("UPDATE `subscription_groups` SET `autoUpdate` = 0 WHERE `isBuiltin` = 1")
            }
        }

        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE `subscription_groups` ADD COLUMN `lastAttemptAt` " +
                        "INTEGER NOT NULL DEFAULT 0",
                )
                db.execSQL("ALTER TABLE `subscription_groups` ADD COLUMN `lastRefreshErrorCode` TEXT")
                db.execSQL(
                    "ALTER TABLE `subscription_groups` ADD COLUMN `lastServerCount` " +
                        "INTEGER NOT NULL DEFAULT 0",
                )
                db.execSQL(
                    "UPDATE `subscription_groups` SET `autoUpdate` = 1 " +
                        "WHERE `subscriptionUrl` != ''",
                )
            }
        }

        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE `subscription_groups` ADD COLUMN `allowInsecureTls` " +
                        "INTEGER NOT NULL DEFAULT 0",
                )
            }
        }

        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE `subscription_groups` ADD COLUMN `refreshGeneration` " +
                        "INTEGER NOT NULL DEFAULT 0",
                )
            }
        }

        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `restore_commit` (" +
                        "`slot` INTEGER NOT NULL, `token` TEXT NOT NULL, PRIMARY KEY(`slot`))",
                )
            }
        }
    }
}
