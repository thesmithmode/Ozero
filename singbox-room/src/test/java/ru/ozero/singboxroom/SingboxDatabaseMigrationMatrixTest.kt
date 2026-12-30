package ru.ozero.singboxroom

import android.content.Context
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import ru.ozero.singboxroom.entity.ProxyChainStep
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class SingboxDatabaseMigrationMatrixTest {
    private lateinit var context: Context
    private val databaseNames = listOf("singbox-v1-migration.db", "singbox-v4-migration.db")

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        databaseNames.forEach { context.deleteDatabase(it) }
    }

    @After
    fun tearDown() {
        databaseNames.forEach { context.deleteDatabase(it) }
    }

    @Test
    fun `version one database preserves rows and applies every migration through seven`() = runBlocking {
        createLegacyDatabase(databaseNames[0], version = 1)
        val database = open(databaseNames[0])
        try {
            assertEquals(7, database.openHelper.writableDatabase.version)
            assertNull(database.restoreCommitDao().latest())

            val groups = database.subscriptionGroupDao()
            assertEquals(true, groups.getById(1)?.autoUpdate)
            assertEquals(false, groups.getById(2)?.autoUpdate)
            assertEquals(true, groups.getById(3)?.autoUpdate)
            assertEquals("preserved group", groups.getById(1)?.name)
            assertEquals(0L, groups.getById(1)?.lastAttemptAt)
            assertNull(groups.getById(1)?.lastRefreshErrorCode)
            assertEquals(0, groups.getById(1)?.lastServerCount)
            assertFalse(groups.getById(1)?.allowInsecureTls ?: true)
            assertEquals(0L, groups.getById(1)?.refreshGeneration)
            assertEquals(321L, groups.getById(1)?.bytesUsed)

            val profiles = database.proxyProfileDao()
            val profile = profiles.getById(41)
            assertEquals("preserved profile", profile?.name)
            assertEquals(byteArrayOf(2, 4, 6).toList(), profile?.beanBlob?.toList())
            assertNull(profile?.probeError)
            assertEquals(0L, profile?.lastProbeAt)

            val chainDao = database.proxyChainDao()
            assertEquals(emptyList(), chainDao.getAll())
            chainDao.insertAll(listOf(ProxyChainStep(profileId = 41, userOrder = 0)))
            assertEquals(listOf(ProxyChainStep(id = 1, profileId = 41, userOrder = 0)), chainDao.getAll())

            val indexes = database.openHelper.writableDatabase.query(
                "SELECT name FROM sqlite_master WHERE type = 'index' AND name LIKE 'index_proxy_chain_steps_%'",
            ).use { cursor ->
                buildList { while (cursor.moveToNext()) add(cursor.getString(0)) }.toSet()
            }
            assertEquals(
                setOf("index_proxy_chain_steps_profileId", "index_proxy_chain_steps_userOrder"),
                indexes,
            )
        } finally {
            database.close()
        }
    }

    @Test
    fun `version four database preserves data while adding insecure tls and generation fields`() = runBlocking {
        createLegacyDatabase(databaseNames[1], version = 4)
        val database = open(databaseNames[1])
        try {
            assertEquals(7, database.openHelper.writableDatabase.version)
            assertNull(database.restoreCommitDao().latest())

            val group = database.subscriptionGroupDao().getById(1)!!
            assertEquals("preserved group", group.name)
            assertEquals("https://remote.example/sub", group.subscriptionUrl)
            assertFalse(group.allowInsecureTls)
            assertEquals(0L, group.refreshGeneration)
            assertEquals(222L, group.lastAttemptAt)
            assertEquals("timeout", group.lastRefreshErrorCode)
            assertEquals(12, group.lastServerCount)

            val profile = database.proxyProfileDao().getById(41)!!
            assertEquals("preserved profile", profile.name)
            assertEquals("timeout", profile.probeError)
            assertEquals(1234L, profile.lastProbeAt)
            assertEquals(
                listOf(ProxyChainStep(id = 9, profileId = 41, userOrder = 2)),
                database.proxyChainDao().getAll(),
            )
        } finally {
            database.close()
        }
    }

    @Test
    fun `versions five and six preserve existing fields during migration`() = runBlocking {
        val name = databaseNames.last()
        for ((version, expectedGeneration) in listOf(5 to 0L, 6 to 17L)) {
            context.deleteDatabase(name)
            createLegacyDatabase(name, version)
            context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use {
                it.execSQL("UPDATE subscription_groups SET allowInsecureTls = 1")
                if (version >= 6) it.execSQL("UPDATE subscription_groups SET refreshGeneration = 17")
            }
            val database = open(name)
            try {
                val group = database.subscriptionGroupDao().getById(1)!!
                assertTrue(group.allowInsecureTls)
                assertEquals(expectedGeneration, group.refreshGeneration)
                assertEquals("preserved profile", database.proxyProfileDao().getById(41)?.name)
                assertEquals(
                    listOf(ProxyChainStep(id = 9, profileId = 41, userOrder = 2)),
                    database.proxyChainDao().getAll(),
                )
            } finally {
                database.close()
            }
        }
    }

    @Test
    fun `migration rejects unexpected columns in each persisted table`() {
        val name = databaseNames.last()
        for (table in listOf("subscription_groups", "proxy_profiles", "proxy_chain_steps", "restore_commit")) {
            context.deleteDatabase(name)
            createLegacyDatabase(name, version = 4)
            context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use {
                if (table == "restore_commit") {
                    it.execSQL("CREATE TABLE restore_commit (slot INTEGER NOT NULL PRIMARY KEY, token TEXT NOT NULL)")
                }
                it.execSQL("ALTER TABLE $table ADD COLUMN unexpected TEXT")
            }
            val database = open(name)
            try {
                val failure = assertFailsWith<IllegalStateException> { database.openHelper.writableDatabase }
                assertTrue(failure.message.orEmpty().contains(table), failure.message)
            } finally {
                database.close()
            }
        }
    }

    @Test
    fun `explicit destructive fallback recreates empty tables and reports database lifecycle`() = runBlocking {
        val name = databaseNames.first()
        createLegacyDatabase(name, version = 1)
        val events = mutableListOf<String>()
        val callback = object : RoomDatabase.Callback() {
            override fun onDestructiveMigration(db: SupportSQLiteDatabase) {
                events += "reset"
            }

            override fun onOpen(db: SupportSQLiteDatabase) {
                events += "open"
            }

            override fun onCreate(db: SupportSQLiteDatabase) {
                events += "create"
            }
        }
        fun buildDatabase() = Room.databaseBuilder(context, SingboxDatabase::class.java, name)
            .fallbackToDestructiveMigration()
            .addCallback(callback)
            .allowMainThreadQueries()
            .build()

        val reset = buildDatabase()
        try {
            assertEquals(0, reset.subscriptionGroupDao().count())
            assertTrue(reset.proxyProfileDao().getByGroupId(1).isEmpty())
            assertTrue(reset.proxyChainDao().getAll().isEmpty())
            assertEquals(listOf("reset", "open"), events)
        } finally {
            reset.close()
        }

        context.deleteDatabase(name)
        events.clear()
        val fresh = buildDatabase()
        try {
            assertEquals(0, fresh.subscriptionGroupDao().count())
            assertEquals(listOf("create", "open"), events)
        } finally {
            fresh.close()
        }
    }

    @Test
    fun `clearing all tables removes migrated groups profiles and chain together`() = runBlocking {
        val name = databaseNames.last()
        createLegacyDatabase(name, version = 4)
        val database = open(name)
        try {
            assertEquals(1, database.proxyChainDao().getAll().size)
            withContext(Dispatchers.IO) { database.clearAllTables() }
            assertTrue(database.proxyChainDao().getAll().isEmpty())
            assertNull(database.proxyProfileDao().getById(41))
            assertEquals(0, database.subscriptionGroupDao().count())
        } finally {
            database.close()
        }
    }

    private fun open(name: String): SingboxDatabase =
        Room.databaseBuilder(context, SingboxDatabase::class.java, name)
            .addMigrations(
                SingboxDatabase.MIGRATION_1_2,
                SingboxDatabase.MIGRATION_2_3,
                SingboxDatabase.MIGRATION_3_4,
                SingboxDatabase.MIGRATION_4_5,
                SingboxDatabase.MIGRATION_5_6,
                SingboxDatabase.MIGRATION_6_7,
            )
            .allowMainThreadQueries()
            .build()

    private fun createLegacyDatabase(name: String, version: Int) {
        val oldSchemaHasRefreshStatus = version >= 4
        val oldSchemaHasChainSteps = version >= 2
        context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { database ->
            val groupColumns = buildList {
                add("id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL")
                add("name TEXT NOT NULL")
                add("subscriptionUrl TEXT NOT NULL")
                add("isBuiltin INTEGER NOT NULL")
                add("autoUpdate INTEGER NOT NULL")
                add("autoUpdateDelay INTEGER NOT NULL")
                add("lastUpdated INTEGER NOT NULL")
                if (oldSchemaHasRefreshStatus) {
                    add("lastAttemptAt INTEGER NOT NULL DEFAULT 0")
                    add("lastRefreshErrorCode TEXT")
                    add("lastServerCount INTEGER NOT NULL DEFAULT 0")
                }
                add("bytesUsed INTEGER NOT NULL")
                add("bytesRemaining INTEGER NOT NULL")
                add("expiryDate INTEGER NOT NULL")
                add("userOrder INTEGER NOT NULL")
                add("updateWhenConnectedOnly INTEGER NOT NULL")
                if (version >= 5) add("allowInsecureTls INTEGER NOT NULL DEFAULT 0")
                if (version >= 6) add("refreshGeneration INTEGER NOT NULL DEFAULT 0")
            }
            database.execSQL("CREATE TABLE subscription_groups (${groupColumns.joinToString()})")
            database.execSQL(
                """INSERT INTO subscription_groups (
                    id, name, subscriptionUrl, isBuiltin, autoUpdate, autoUpdateDelay, lastUpdated,
                    ${if (oldSchemaHasRefreshStatus) "lastAttemptAt, lastRefreshErrorCode, lastServerCount," else ""}
                    bytesUsed, bytesRemaining, expiryDate, userOrder, updateWhenConnectedOnly
                ) VALUES (
                    1, 'preserved group', 'https://remote.example/sub', 1, 0, 360, 100,
                    ${if (oldSchemaHasRefreshStatus) "222, 'timeout', 12," else ""}
                    321, 654, 987, 3, 0
                )
                """.trimIndent(),
            )
            if (version == 1) {
                database.execSQL(
                    """INSERT INTO subscription_groups (
                        id, name, subscriptionUrl, isBuiltin, autoUpdate, autoUpdateDelay, lastUpdated,
                        bytesUsed, bytesRemaining, expiryDate, userOrder, updateWhenConnectedOnly
                    ) VALUES (2, 'builtin manual', '', 1, 1, 360, 0, 0, 0, 0, 4, 0)
                    """.trimIndent(),
                )
                database.execSQL(
                    """INSERT INTO subscription_groups (
                        id, name, subscriptionUrl, isBuiltin, autoUpdate, autoUpdateDelay, lastUpdated,
                        bytesUsed, bytesRemaining, expiryDate, userOrder, updateWhenConnectedOnly
                    ) VALUES (3, 'user remote', 'https://user.example/sub', 0, 0, 360, 0, 0, 0, 0, 5, 0)
                    """.trimIndent(),
                )
            }

            createLegacyProfileTable(database, version >= 3)

            if (oldSchemaHasChainSteps) createChainStepsTable(database)
            database.setVersion(version)
        }
    }

    private fun createChainStepsTable(database: android.database.sqlite.SQLiteDatabase) {
        database.execSQL(
            """CREATE TABLE proxy_chain_steps (
                id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                profileId INTEGER NOT NULL,
                userOrder INTEGER NOT NULL,
                FOREIGN KEY(profileId) REFERENCES proxy_profiles(id) ON UPDATE NO ACTION ON DELETE CASCADE
            )
            """.trimIndent(),
        )
        database.execSQL("CREATE INDEX index_proxy_chain_steps_profileId ON proxy_chain_steps(profileId)")
        database.execSQL("CREATE INDEX index_proxy_chain_steps_userOrder ON proxy_chain_steps(userOrder)")
        database.execSQL("INSERT INTO proxy_chain_steps (id, profileId, userOrder) VALUES (9, 41, 2)")
    }
}

private fun createLegacyProfileTable(database: android.database.sqlite.SQLiteDatabase, hasProbeFields: Boolean) {
    val profileColumns = buildList {
        add("id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL")
        add("groupId INTEGER NOT NULL")
        add("name TEXT NOT NULL")
        add("beanBlob BLOB NOT NULL")
        add("protocolType INTEGER NOT NULL")
        add("userOrder INTEGER NOT NULL")
        add("latencyMs INTEGER NOT NULL")
        if (hasProbeFields) {
            add("probeError TEXT")
            add("lastProbeAt INTEGER NOT NULL DEFAULT 0")
        }
        add("FOREIGN KEY(groupId) REFERENCES subscription_groups(id) ON UPDATE NO ACTION ON DELETE CASCADE")
    }
    database.execSQL("CREATE TABLE proxy_profiles (${profileColumns.joinToString()})")
    database.execSQL("CREATE INDEX index_proxy_profiles_groupId ON proxy_profiles(groupId)")
    database.execSQL(
        """INSERT INTO proxy_profiles (
            id, groupId, name, beanBlob, protocolType, userOrder, latencyMs
            ${if (hasProbeFields) ", probeError, lastProbeAt" else ""}
        ) VALUES (
            41, 1, 'preserved profile', X'020406', 7, 8, 9
            ${if (hasProbeFields) ", 'timeout', 1234" else ""}
        )
        """.trimIndent(),
    )
}
