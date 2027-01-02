package ru.ozero.app.settings

import androidx.datastore.preferences.core.edit
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.settings.ByeDpiUiSettings
import ru.ozero.enginescore.settings.SettingsKeys
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.TrafficMode
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SettingsImportedPreferencesRecoveryTest : SettingsRepositoryFixture() {
    @Test
    fun `migrated retired selection stays disabled until user selects a new engine`() = runTest {
        dataStore.edit {
            it[SettingsKeys.MANUAL_ENGINE] = "TGWSS"
            it[SettingsKeys.ENGINE_AUTO_PRIORITY] = "TGWSS,WARP,FPTN"
            it[SettingsKeys.AUTO_START] = true
            it[SettingsKeys.TRAFFIC_MODE] = TrafficMode.PROXY.name
        }
        val imported = dataStore.data.first()
        assertTrue(LegacyEnginePreferencesMigration.shouldMigrate(imported))
        dataStore.updateData { LegacyEnginePreferencesMigration.migrate(it) }
        val migrated = repository.settings.first()
        assertTrue(migrated.engineConfirmationRequired)
        assertFalse(migrated.autoStart)
        assertNull(migrated.manualEngine)
        assertEquals(listOf(EngineId.WARP, EngineId.FPTN), migrated.engineAutoPriority.take(2))
        assertEquals(TrafficMode.PROXY, migrated.trafficMode)

        repository.setManualEngine(EngineId.FPTN)
        repository.setAutoStart(true)
        val reopened = SettingsRepositoryImpl(dataStore, autoStartGateway).settings.first()
        assertEquals(EngineId.FPTN, reopened.manualEngine)
        assertFalse(reopened.engineConfirmationRequired)
        assertTrue(reopened.autoStart)
        assertEquals(TrafficMode.PROXY, reopened.trafficMode)
        assertFalse(LegacyEnginePreferencesMigration.shouldMigrate(dataStore.data.first()))
    }

    @Test
    fun `malformed imported settings can be replaced while unrelated choices survive`() = runTest {
        dataStore.edit {
            it[SettingsKeys.BYDPI_UI_SETTINGS_JSON] = "{broken"
            it[SettingsKeys.CUSTOM_DNS_SERVERS] = "bad,192.0.2.9"
            it[SettingsKeys.TRAFFIC_MODE] = "invalid"
            it[SettingsKeys.IPV6_ENABLED] = true
        }
        val recovered = repository.settings.first()
        assertEquals(ByeDpiUiSettings.DEFAULT, recovered.byedpiUiSettings)
        assertEquals(listOf("192.0.2.9"), recovered.customDnsServers)
        assertEquals(SettingsModel.DEFAULT_TRAFFIC_MODE, recovered.trafficMode)

        val edited = ByeDpiUiSettings.DEFAULT.copy(splitPosition = 7)
        repository.setByedpiUiSettings(edited)
        repository.setCustomDnsServers(listOf("2001:db8::1"))
        repository.setTrafficMode(TrafficMode.PROXY)
        val reopened = SettingsRepositoryImpl(dataStore, autoStartGateway).settings.first()
        assertEquals(edited, reopened.byedpiUiSettings)
        assertEquals(listOf("2001:db8::1"), reopened.customDnsServers)
        assertEquals(TrafficMode.PROXY, reopened.trafficMode)
        assertTrue(reopened.ipv6Enabled)
    }
}
