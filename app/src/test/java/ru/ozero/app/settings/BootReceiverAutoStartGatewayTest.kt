package ru.ozero.app.settings

import android.app.Application
import androidx.datastore.preferences.core.preferencesOf
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import ru.ozero.app.BootReceiver
import ru.ozero.enginescore.settings.SettingsKeys
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BootReceiverAutoStartGatewayTest {

    @After
    fun clearAutoStartPreference() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        BootReceiver.prefs(context).edit().clear().commit()
    }

    @Test
    fun `enabling auto start persists true through boot receiver preferences`() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val gateway = BootReceiverAutoStartGateway(context)
        BootReceiver.prefs(context).edit().clear().commit()

        gateway.setAutoStart(true)

        assertEquals(true, BootReceiver.prefs(context).getBoolean("auto_start_on_boot", false))
    }

    @Test
    fun `disabling auto start persists false through boot receiver preferences`() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val gateway = BootReceiverAutoStartGateway(context)
        BootReceiver.setAutoStart(context, true)

        gateway.setAutoStart(false)

        assertEquals(false, BootReceiver.prefs(context).getBoolean("auto_start_on_boot", true))
    }

    @Test
    fun `legacy migration copies only missing auto start and preserves durable settings`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val legacy = BootReceiver.prefs(context)
        legacy.edit().clear().commit()
        val migration = LegacyAutoStartPreferencesMigration(legacy)
        val initial = preferencesOf(SettingsKeys.IPV6_ENABLED to true)
        assertFalse(migration.shouldMigrate(initial))
        legacy.edit().putBoolean("auto_start_on_boot", true).putString("other", "keep").commit()
        assertTrue(migration.shouldMigrate(initial))
        val migrated = migration.migrate(initial)
        assertEquals(true, migrated[SettingsKeys.AUTO_START])
        assertEquals(true, migrated[SettingsKeys.IPV6_ENABLED])
        val restored = preferencesOf(SettingsKeys.AUTO_START to false, SettingsKeys.IPV6_ENABLED to true)
        assertFalse(migration.shouldMigrate(restored))
        assertEquals(restored, migration.migrate(restored))
        migration.cleanUp()
        assertEquals("keep", legacy.getString("other", null))
        legacy.edit().putBoolean("auto_start_on_boot", false).commit()
        assertEquals(false, migration.migrate(initial)[SettingsKeys.AUTO_START])
    }
}
