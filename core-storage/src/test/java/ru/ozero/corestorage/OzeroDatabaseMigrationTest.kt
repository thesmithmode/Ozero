package ru.ozero.corestorage

import android.content.Context
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import ru.ozero.corestorage.entity.SessionStatsEntity
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class OzeroDatabaseMigrationTest {
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.deleteDatabase(OzeroDatabase.DATABASE_NAME)
        context.openOrCreateDatabase(OzeroDatabase.DATABASE_NAME, Context.MODE_PRIVATE, null).use { legacy ->
            legacy.execSQL(
                """CREATE TABLE servers (
                    id TEXT NOT NULL, country TEXT NOT NULL, role TEXT NOT NULL, protocol TEXT NOT NULL,
                    uri TEXT NOT NULL, port INTEGER NOT NULL, priority INTEGER NOT NULL,
                    isAlive INTEGER NOT NULL, lastCheckedAt INTEGER NOT NULL, PRIMARY KEY(id)
                )
                """.trimIndent(),
            )
            legacy.execSQL(
                """CREATE TABLE app_split_rules (
                    packageName TEXT NOT NULL, isExcluded INTEGER NOT NULL, PRIMARY KEY(packageName)
                )
                """.trimIndent(),
            )
            legacy.execSQL(
                """INSERT INTO servers (id, country, role, protocol, uri, port, priority, isAlive, lastCheckedAt)
                    VALUES ('legacy', 'US', 'entry', 'vless', 'legacy.example', 443, 7, 1, 123)
                """.trimIndent(),
            )
            legacy.execSQL(
                """CREATE TABLE connection_logs (
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, engineId TEXT NOT NULL, connectedAt INTEGER NOT NULL,
                    disconnectedAt INTEGER, bytesIn INTEGER NOT NULL, bytesOut INTEGER NOT NULL, disconnectReason TEXT
                )
                """.trimIndent(),
            )
            legacy.execSQL(
                "INSERT INTO connection_logs (engineId, connectedAt, bytesIn, bytesOut) VALUES ('fixture', 1, 0, 0)",
            )
            legacy.setVersion(1)
        }
    }

    @After
    fun tearDown() {
        context.deleteDatabase(OzeroDatabase.DATABASE_NAME)
    }

    @Test
    fun `production database factory upgrades legacy schema through every migration`() = runBlocking {
        val database = OzeroDatabase.create(context)
        try {
            val sqlite = database.openHelper.writableDatabase
            assertEquals(5, sqlite.version)

            val migratedServer = database.serverDao().findById("legacy")
            assertEquals("US", migratedServer?.country)
            assertEquals(7, migratedServer?.priority)
            assertNull(migratedServer?.pairId)

            val tables = sqlite.query(
                "SELECT name FROM sqlite_master WHERE type = 'table' ORDER BY name",
            ).use { cursor ->
                buildList { while (cursor.moveToNext()) add(cursor.getString(0)) }
            }
            assertFalse("connection_logs" in tables)
            assertTrue("session_stats" in tables)

            val statsDao = database.sessionStatsDao()
            assertEquals(emptyList(), statsDao.observeRecent(limit = 10).first())
            statsDao.insertStart(
                SessionStatsEntity(
                    engineId = "WARP",
                    startedAt = 456L,
                    finalStatus = SessionStatsEntity.STATUS_RUNNING,
                ),
            )
            val stored = database.openHelper.writableDatabase.query("SELECT engineId, startedAt FROM session_stats")
                .use { cursor ->
                    check(cursor.moveToFirst())
                    cursor.getString(0) to cursor.getLong(1)
                }
            assertEquals("WARP" to 456L, stored)
        } finally {
            database.close()
        }
    }

    @Test
    fun `migration rejects an unexpected server column`() {
        assertRejectedSchema("ALTER TABLE servers ADD COLUMN extra INTEGER", "servers")
    }

    @Test
    fun `migration rejects a missing split rule table`() {
        assertRejectedSchema("DROP TABLE app_split_rules", "app_split_rules")
    }

    @Test
    fun `migration rejects an incompatible preexisting statistics table`() {
        assertRejectedSchema("CREATE TABLE session_stats (id INTEGER PRIMARY KEY)", "session_stats")
    }

    private fun assertRejectedSchema(sql: String, table: String) {
        context.openOrCreateDatabase(OzeroDatabase.DATABASE_NAME, Context.MODE_PRIVATE, null).use {
            it.execSQL(sql)
        }
        val database = OzeroDatabase.create(context)
        try {
            val failure = assertFailsWith<IllegalStateException> { database.openHelper.writableDatabase }
            assertTrue(failure.message.orEmpty().contains(table), failure.message)
        } finally {
            database.close()
        }
        context.openOrCreateDatabase(OzeroDatabase.DATABASE_NAME, Context.MODE_PRIVATE, null).use { legacy ->
            assertEquals(1, legacy.version)
            legacy.rawQuery("SELECT COUNT(*) FROM connection_logs", null).use {
                assertTrue(it.moveToFirst())
                assertEquals(1, it.getInt(0))
            }
            legacy.rawQuery("SELECT id FROM servers", null).use {
                assertTrue(it.moveToFirst())
                assertEquals("legacy", it.getString(0))
            }
        }
    }

    @Test
    fun `explicit destructive recovery recreates empty tables and reports the reset before opening`() {
        val events = mutableListOf<String>()
        val callback = object : RoomDatabase.Callback() {
            override fun onCreate(db: SupportSQLiteDatabase) {
                events.add("create")
            }

            override fun onDestructiveMigration(db: SupportSQLiteDatabase) {
                events.add("reset")
            }

            override fun onOpen(db: SupportSQLiteDatabase) {
                events.add("open")
            }
        }
        fun open() = Room.databaseBuilder(context, OzeroDatabase::class.java, OzeroDatabase.DATABASE_NAME)
            .fallbackToDestructiveMigration()
            .addCallback(callback)
            .build()

        val recovered = open()
        try {
            val db = recovered.openHelper.writableDatabase
            assertEquals(listOf("reset", "open"), events)
            for (table in listOf("servers", "app_split_rules", "session_stats")) {
                db.query("SELECT COUNT(*) FROM $table").use {
                    assertTrue(it.moveToFirst())
                    assertEquals(0, it.getInt(0))
                }
            }
        } finally {
            recovered.close()
        }

        context.deleteDatabase(OzeroDatabase.DATABASE_NAME)
        events.clear()
        val fresh = open()
        try {
            assertEquals(5, fresh.openHelper.writableDatabase.version)
            assertEquals(listOf("create", "open"), events)
        } finally {
            fresh.close()
        }
    }
}
