package ru.ozero.corestorage

import androidx.room.Room
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import ru.ozero.corestorage.entity.AppSplitRule
import kotlin.test.assertEquals

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class AppSplitRuleDaoDeleteTest {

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
}
