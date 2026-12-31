package ru.ozero.corestorage

import android.database.sqlite.SQLiteException
import androidx.room.Room
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import ru.ozero.corestorage.dao.AppSplitRuleDao
import ru.ozero.corestorage.entity.AppSplitRule
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class AppSplitRuleDaoDeleteTest {

    @Test
    fun `clear preserves all rules when reading the mode snapshot fails`() = runBlocking {
        val dao = FailingSnapshotDao(IllegalStateException("read failed"))
        var permissionChecked = false

        dao.clearModeSnapshot(false) {
            permissionChecked = true
            true
        }

        assertEquals(false, permissionChecked)
        assertEquals(emptyList(), dao.deleted)
        assertEquals(listOf(AppSplitRule("keep")), dao.observeAll().first())
    }

    @Test
    fun `clear propagates cancellation while reading the mode snapshot`() = runBlocking {
        val failure = CancellationException("cancelled")
        val dao = FailingSnapshotDao(failure)
        var permissionChecked = false

        val thrown = assertFailsWith<CancellationException> {
            dao.clearModeSnapshot(true) {
                permissionChecked = true
                true
            }
        }

        assertEquals(failure, thrown)
        assertEquals(false, permissionChecked)
        assertEquals(emptyList(), dao.deleted)
        assertEquals(listOf(AppSplitRule("keep")), dao.observeAll().first())
    }

    @Test
    fun `clear with permission removes selected mode and preserves opposite mode`() = runBlocking {
        val database = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), OzeroDatabase::class.java)
            .allowMainThreadQueries().build()
        try {
            val dao = database.appSplitRuleDao()
            val included = AppSplitRule("included")
            val excluded = AppSplitRule("excluded", isExcluded = true)
            dao.replaceAll(listOf(included, excluded))

            dao.clearModeSnapshot(false)

            assertEquals(listOf(excluded), dao.observeAll().first())
            dao.clearModeSnapshot(true) { true }
            assertEquals(emptyList(), dao.observeAll().first())
        } finally {
            database.close()
        }
    }

    private class FailingSnapshotDao(private val failure: Exception) : AppSplitRuleDao {
        private val rules = mutableListOf(AppSplitRule("keep"))
        val deleted = mutableListOf<String>()

        override suspend fun upsert(rule: AppSplitRule) {
            rules += rule
        }

        override fun observeAll() = flowOf(rules.toList())
        override suspend fun getForMode(isExcluded: Boolean): List<AppSplitRule> = throw failure

        override suspend fun delete(packageName: String) {
            deleted += packageName
            rules.removeAll { it.packageName == packageName }
        }

        override suspend fun deleteForModeAndPackages(isExcluded: Boolean, packageNames: List<String>) {
            deleted += packageNames
            rules.removeAll { it.isExcluded == isExcluded && it.packageName in packageNames }
        }

        override suspend fun deleteAll() {
            rules.clear()
        }
    }

    @Test
    fun `clear checks permission after reading snapshot before deletion`() = runBlocking {
        val database = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), OzeroDatabase::class.java)
            .allowMainThreadQueries().build()
        try {
            val dao = database.appSplitRuleDao()
            val rule = AppSplitRule("keep")
            dao.upsert(rule)
            var checked = false
            dao.clearModeSnapshot(false) {
                checked = true
                false
            }
            assertEquals(true, checked)
            assertEquals(listOf(rule), dao.observeAll().first())
            assertFailsWith<CancellationException> {
                dao.clearModeSnapshot(false) { throw CancellationException("cancelled") }
            }
            assertEquals(listOf(rule), dao.observeAll().first())
        } finally {
            database.close()
        }
    }

    @Test
    fun `delete removes only the requested package and tolerates missing package`() = runBlocking {
        val database = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), OzeroDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val dao = database.appSplitRuleDao()
            val requested = AppSplitRule("org.example.remove", isExcluded = true)
            val retained = AppSplitRule("org.example.keep")
            dao.upsert(requested)
            dao.upsert(retained)

            dao.delete("org.example.missing")
            assertEquals(
                mapOf(requested.packageName to requested, retained.packageName to retained),
                dao.observeAll().first().associateBy(AppSplitRule::packageName),
            )

            dao.delete(requested.packageName)
            assertEquals(
                mapOf(retained.packageName to retained),
                dao.observeAll().first().associateBy(AppSplitRule::packageName),
            )
        } finally {
            database.close()
        }
    }

    @Test
    fun `clear snapshot deletes only its original package ids still in the original mode`() = runBlocking {
        val database = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), OzeroDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val dao = database.appSplitRuleDao()
            val old = AppSplitRule("old")
            val moved = AppSplitRule("moved", isExcluded = true)
            val later = AppSplitRule("later")
            val opposite = AppSplitRule("opposite", isExcluded = true)
            dao.replaceAll(listOf(old, moved, later, opposite))
            dao.deleteModeSnapshot(false, emptyList())
            assertEquals(setOf(old, moved, later, opposite), dao.observeAll().first().toSet())
            dao.deleteModeSnapshot(false, listOf("old", "moved", "missing"))
            assertEquals(setOf(moved, later, opposite), dao.observeAll().first().toSet())
        } finally {
            database.close()
        }
    }

    @Test
    fun `exclude mode snapshot preserves moved and newly excluded rules at the bind boundary`() = runBlocking {
        val database = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), OzeroDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val dao = database.appSplitRuleDao()
            val moved = AppSplitRule("moved")
            val later = AppSplitRule("later", isExcluded = true)
            val unrelated = AppSplitRule("unrelated")
            val retained = setOf(moved, later, unrelated)
            for (snapshotSize in listOf(998, 999)) {
                val selected = (1..snapshotSize - 2).map { AppSplitRule("excluded-$it", isExcluded = true) }
                val ids = selected.map(AppSplitRule::packageName) + listOf(moved.packageName, "missing")
                dao.replaceAll(selected + retained)

                dao.deleteModeSnapshot(true, ids)

                assertEquals(retained, dao.observeAll().first().toSet(), "snapshot size $snapshotSize")
            }
        } finally {
            database.close()
        }
    }

    @Test
    fun `multi chunk snapshot clear rolls back all rows if a later chunk fails`() = runBlocking {
        val database = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), OzeroDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val dao = database.appSplitRuleDao()
            val selected = (0..1000).map { AppSplitRule("selected-$it") }
            val opposite = AppSplitRule("opposite", isExcluded = true)
            val ids = selected.map(AppSplitRule::packageName)
            dao.replaceAll(selected + opposite)
            database.openHelper.writableDatabase.execSQL(
                """CREATE TRIGGER fail_last_clear BEFORE DELETE ON app_split_rules
                   WHEN OLD.packageName = 'selected-1000'
                   BEGIN SELECT RAISE(ABORT, 'fixture write failure'); END""",
            )
            assertFailsWith<SQLiteException> { dao.deleteModeSnapshot(false, ids) }
            assertEquals((selected + opposite).toSet(), dao.observeAll().first().toSet())
            database.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_last_clear")
            dao.deleteModeSnapshot(false, ids)
            assertEquals(listOf(opposite), dao.observeAll().first())
        } finally {
            database.close()
        }
    }
}
