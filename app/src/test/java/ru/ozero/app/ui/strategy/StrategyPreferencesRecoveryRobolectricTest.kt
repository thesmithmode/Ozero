package ru.ozero.app.ui.strategy

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.io.IOException
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertFailsWith

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class StrategyPreferencesRecoveryRobolectricTest {
    @Test
    fun wrongTypeValuesCannotBeExportedAndExplicitRepairCanBeRolledBackExactly() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val cases: List<Pair<String, Any>> = listOf(
            "text" to "legacy",
            "long" to 42L,
            "boolean" to true,
            "float" to 1.5f,
            "string set" to setOf("one", "two"),
        )
        cases.forEach { (label, value) ->
            val prefs = context.getSharedPreferences("strategy-recovery-${UUID.randomUUID()}", Context.MODE_PRIVATE)
            val editor = prefs.edit().putString("unrelated-setting", "keep")
            when (value) {
                is String -> editor.putString(REQUESTS, value)
                is Long -> editor.putLong(REQUESTS, value)
                is Boolean -> editor.putBoolean(REQUESTS, value)
                is Float -> editor.putFloat(REQUESTS, value)
                is Set<*> -> editor.putStringSet(REQUESTS, value.filterIsInstance<String>().toSet())
            }
            assertTrue(label, editor.commit())
            val before = prefs.all.toMap()
            val store = SharedPrefsStrategyTestSettingsStore(prefs)
            assertFailsWith<IOException>(label) { store.loadForBackup() }
            assertEquals(label, before, prefs.all)

            val repair = store.prepareBackupWrite { it.copy(requestsPerDomain = 7) }
            repair.write()
            assertEquals(label, 7, store.loadForBackup().requestsPerDomain)
            assertEquals(label, "keep", prefs.getString("unrelated-setting", null))
            repair.rollback()
            assertEquals(label, before, prefs.all)
            assertFailsWith<IOException>(label) { store.loadForBackup() }
        }
    }

    @Test
    fun externallyChangedOwnedPreferenceBlocksRollbackWithoutErasingTheNewValue() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = context.getSharedPreferences("strategy-conflict-${UUID.randomUUID()}", Context.MODE_PRIVATE)
        val store = SharedPrefsStrategyTestSettingsStore(prefs)
        store.save(StrategyTestSettings(requestsPerDomain = 2))
        val change = store.prepareBackupWrite { it.copy(requestsPerDomain = 7) }
        change.write()
        assertEquals(7, store.load().requestsPerDomain)
        assertTrue(prefs.edit().putInt(REQUESTS, 9).commit())
        assertFailsWith<IOException> { change.rollback() }
        assertEquals(9, store.loadForBackup().requestsPerDomain)
        val retry = store.prepareBackupWrite { it.copy(requestsPerDomain = 4) }
        retry.write()
        assertEquals(4, store.loadForBackup().requestsPerDomain)
        retry.rollback()
        assertEquals(9, store.loadForBackup().requestsPerDomain)
    }

    @Test
    fun preparedRestoreRefusesAnInterveningPreferenceEditWithoutOverwritingIt() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = context.getSharedPreferences("strategy-admission-${UUID.randomUUID()}", Context.MODE_PRIVATE)
        val store = SharedPrefsStrategyTestSettingsStore(prefs)
        store.save(StrategyTestSettings(requestsPerDomain = 2))
        val prepared = store.prepareBackupWrite { it.copy(requestsPerDomain = 7) }
        assertTrue(prefs.edit().putInt(REQUESTS, 9).putString("unrelated", "keep").commit())
        assertFailsWith<IOException> { prepared.write() }
        prepared.rollback()
        assertEquals(9, store.loadForBackup().requestsPerDomain)
        assertEquals("keep", prefs.getString("unrelated", null))
    }

    @Test
    fun rollbackRejectsAnInterveningOwnedSaveEvenWhenBytesAreEqual() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = context.getSharedPreferences("strategy-generation-${UUID.randomUUID()}", Context.MODE_PRIVATE)
        val store = SharedPrefsStrategyTestSettingsStore(prefs)
        store.save(StrategyTestSettings(requestsPerDomain = 2))
        val prepared = store.prepareBackupWrite { it.copy(requestsPerDomain = 7) }
        prepared.write()
        val published = store.load()
        store.save(published)

        assertFailsWith<IOException> { prepared.rollback() }
        assertEquals(7, store.loadForBackup().requestsPerDomain)
    }

    private companion object {
        const val REQUESTS = "byedpi_proxytest_requests_per_domain"
    }
}
