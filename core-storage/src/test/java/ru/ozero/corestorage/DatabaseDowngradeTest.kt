package ru.ozero.corestorage

import androidx.room.DatabaseConfiguration
import androidx.room.RoomDatabase
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import java.util.concurrent.Executor
import kotlin.test.assertEquals
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import ru.ozero.corestorage.entity.AppSplitRule

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class DatabaseDowngradeTest {
    @Test
    fun `downgrade without Room callbacks recreates writable tables`() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val name = "downgrade.db"
        val executor = Executor { it.run() }
        fun openDatabase(): OzeroDatabase = OzeroDatabase_Impl().apply {
            init(
                DatabaseConfiguration(
                    context, name, FrameworkSQLiteOpenHelperFactory(), RoomDatabase.MigrationContainer(),
                    null, true, RoomDatabase.JournalMode.TRUNCATE, executor, executor, null,
                    false, true, null, null, null, null, null, emptyList(), emptyList(),
                ),
            )
        }
        try {
            val rule = AppSplitRule("com.example", isExcluded = true)
            val version = openDatabase().useDatabase { database ->
                val dao = database.appSplitRuleDao()
                dao.upsert(rule)
                assertEquals(listOf(rule), dao.observeAll().first())
                val sqlite = database.openHelper.writableDatabase
                sqlite.version.also { sqlite.version = it + 1 }
            }
            openDatabase().useDatabase { database ->
                assertEquals(version, database.openHelper.writableDatabase.version)
                val dao = database.appSplitRuleDao()
                assertEquals(emptyList(), dao.observeAll().first())
                dao.upsert(rule)
                assertEquals(listOf(rule), dao.observeAll().first())
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    private inline fun <T> OzeroDatabase.useDatabase(block: (OzeroDatabase) -> T): T =
        try {
            block(this)
        } finally {
            close()
        }
}
