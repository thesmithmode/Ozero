package ru.ozero.app.settings

import androidx.datastore.preferences.core.edit
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.settings.SettingsKeys
import ru.ozero.enginescore.settings.TrafficMode
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SettingsRepositoryEngineSelectionTest : SettingsRepositoryFixture() {
    @Test
    fun `legacy MASQUE preference survives changing manual engine before transport is saved`() = runTest {
        dataStore.edit { it[SettingsKeys.MANUAL_ENGINE] = EngineId.MASQUE.name }
        assertEquals(EngineId.MASQUE, repository.settings.first().warpTransport)

        repository.setManualEngine(EngineId.FPTN)

        assertEquals(EngineId.MASQUE, repository.settings.first().warpTransport)
        assertEquals(EngineId.MASQUE.name, dataStore.data.first()[SettingsKeys.WARP_TRANSPORT])
    }

    @Test
    fun `transport preference persists without changing manual or Auto selection`() = runTest {
        repository.setManualEngine(EngineId.WARP)
        repository.setWarpTransport(EngineId.MASQUE)
        assertEquals(EngineId.WARP, repository.settings.first().manualEngine)
        assertEquals(EngineId.MASQUE, repository.settings.first().warpTransport)
        repository.setManualEngine(null)
        repository.setWarpTransport(EngineId.WARP)
        assertNull(repository.settings.first().manualEngine)
        assertEquals(EngineId.WARP, repository.settings.first().warpTransport)
    }

    @Test
    fun `singbox ByeDPI upstream persists independently of manual engine`() = runTest {
        assertFalse(repository.settings.first().singboxUseByeDpiUpstream)
        repository.setManualEngine(EngineId.SINGBOX)
        repository.setSingboxUseByeDpiUpstream(true)
        assertTrue(repository.settings.first().singboxUseByeDpiUpstream)
        assertEquals(EngineId.SINGBOX, repository.settings.first().manualEngine)
        repository.setSingboxUseByeDpiUpstream(false)
        assertFalse(repository.settings.first().singboxUseByeDpiUpstream)
    }

    @Test
    fun `removed engine selection disables autostart and leaves network settings intact`() = runTest {
        dataStore.edit { prefs ->
            prefs[SettingsKeys.MANUAL_ENGINE] = "MASTERDNS"
            prefs[SettingsKeys.AUTO_START] = true
            prefs[SettingsKeys.ENGINE_AUTO_PRIORITY] = "MASTERDNS,WARP,FPTN"
            prefs[SettingsKeys.IPV6_ENABLED] = true
            prefs[SettingsKeys.CUSTOM_DNS_SERVERS] = "1.1.1.1"
        }

        val current = repository.settings.first()
        assertNull(current.manualEngine)
        assertFalse(current.autoStart)
        assertTrue(current.ipv6Enabled)
        assertEquals(listOf("1.1.1.1"), current.customDnsServers)
        assertEquals(listOf(EngineId.WARP, EngineId.FPTN), current.engineAutoPriority.take(2))
        assertTrue(autoStartGateway.invocations.isEmpty())

        repository.setAutoStart(true)
        assertTrue(repository.settings.first().autoStart)
        assertNull(dataStore.data.first()[SettingsKeys.MANUAL_ENGINE])
    }

    @Test
    fun `confirming a retired engine never restores an implicitly saved autostart`() = runTest {
        for (priority in listOf<String?>(null, "MASTERDNS,TGWSS")) {
            dataStore.edit { prefs ->
                prefs[SettingsKeys.MANUAL_ENGINE] = "MASTERDNS"
                prefs[SettingsKeys.AUTO_START] = true
                prefs[SettingsKeys.IPV6_ENABLED] = true
                if (priority == null) {
                    prefs.remove(SettingsKeys.ENGINE_AUTO_PRIORITY)
                } else {
                    prefs[SettingsKeys.ENGINE_AUTO_PRIORITY] = priority
                }
            }
            autoStartGateway.invocations.clear()
            assertTrue(repository.settings.first().engineConfirmationRequired)
            assertFalse(repository.settings.first().autoStart)

            repository.confirmEngineSelection()
            val confirmed = repository.settings.first()
            assertFalse(confirmed.engineConfirmationRequired)
            assertFalse(confirmed.autoStart)
            assertNull(confirmed.manualEngine)
            assertTrue(confirmed.ipv6Enabled)
            assertNull(dataStore.data.first()[SettingsKeys.ENGINE_AUTO_PRIORITY])
            assertTrue(autoStartGateway.invocations.isEmpty())

            repository.setAutoStart(true)
            assertTrue(repository.settings.first().autoStart)
            assertEquals(listOf(true), autoStartGateway.invocations)
        }
    }

    @Test
    fun `legacy preference migration is idempotent and disables automatic connection`() = runTest {
        dataStore.edit {
            it[SettingsKeys.MANUAL_ENGINE] = "MASTERDNS"
            it[SettingsKeys.AUTO_START] = true
            it[SettingsKeys.ENGINE_AUTO_PRIORITY] = "MASTERDNS,WARP,FPTN"
            it[SettingsKeys.IPV6_ENABLED] = true
        }
        val original = dataStore.data.first()
        assertTrue(LegacyEnginePreferencesMigration.shouldMigrate(original))
        val migrated = LegacyEnginePreferencesMigration.migrate(original)
        assertNull(migrated[SettingsKeys.MANUAL_ENGINE])
        assertEquals(false, migrated[SettingsKeys.AUTO_START])
        assertEquals("WARP,FPTN", migrated[SettingsKeys.ENGINE_AUTO_PRIORITY])
        assertEquals(true, migrated[SettingsKeys.IPV6_ENABLED])
        assertFalse(LegacyEnginePreferencesMigration.shouldMigrate(migrated))
    }

    @Test
    fun `legacy priority migration preserves active selection and removes empty priority`() = runTest {
        dataStore.edit {
            it[SettingsKeys.MANUAL_ENGINE] = "WARP"
            it[SettingsKeys.AUTO_START] = true
            it[SettingsKeys.ENGINE_AUTO_PRIORITY] = "MASTERDNS, masterdns "
        }
        val original = dataStore.data.first()
        assertTrue(LegacyEnginePreferencesMigration.shouldMigrate(original))
        val migrated = LegacyEnginePreferencesMigration.migrate(original)
        assertEquals("WARP", migrated[SettingsKeys.MANUAL_ENGINE])
        assertEquals(true, migrated[SettingsKeys.AUTO_START])
        assertNull(migrated[SettingsKeys.ENGINE_AUTO_PRIORITY])
        assertFalse(LegacyEnginePreferencesMigration.shouldMigrate(migrated))

        val withoutPriority = migrated.toMutablePreferences().apply {
            this[SettingsKeys.MANUAL_ENGINE] = "MASTERDNS"
        }
        assertTrue(LegacyEnginePreferencesMigration.shouldMigrate(withoutPriority))
        val cleaned = LegacyEnginePreferencesMigration.migrate(withoutPriority)
        assertNull(cleaned[SettingsKeys.MANUAL_ENGINE])
        assertEquals(false, cleaned[SettingsKeys.AUTO_START])
        assertNull(cleaned[SettingsKeys.ENGINE_AUTO_PRIORITY])
        assertFalse(LegacyEnginePreferencesMigration.shouldMigrate(cleaned))
    }

    @Test
    fun `setManualEngine stores engine id and null clears it`() = runTest {
        repository.setManualEngine(EngineId.FPTN)
        assertEquals(EngineId.FPTN, repository.settings.first().manualEngine)

        repository.setManualEngine(null)
        assertNull(repository.settings.first().manualEngine)
    }

    @Test
    fun `setManualEngine accepts every EngineId value in proxy mode`() = runTest {
        repository.setTrafficMode(TrafficMode.PROXY)
        EngineId.entries.forEach { engine ->
            repository.setManualEngine(engine)
            assertEquals(engine, repository.settings.first().manualEngine)
        }
    }

    @Test
    fun `Opera selection is retained in both traffic modes`() = runTest {
        repository.setManualEngine(EngineId.OPERA)
        assertEquals(EngineId.OPERA, repository.settings.first().manualEngine)
        repository.setTrafficMode(TrafficMode.PROXY)
        repository.setManualEngine(EngineId.OPERA)
        assertEquals(EngineId.OPERA, repository.settings.first().manualEngine)
        repository.setTrafficMode(TrafficMode.TUN)
        assertEquals(EngineId.OPERA, repository.settings.first().manualEngine)
    }

    @Test
    fun `retired Telegram selections never become an implicit automatic connection`() = runTest {
        for (manual in listOf("TGWSS", null)) {
            dataStore.edit {
                it.clear()
                if (manual != null) it[SettingsKeys.MANUAL_ENGINE] = manual
                it[SettingsKeys.AUTO_START] = true
                it[SettingsKeys.ENGINE_AUTO_PRIORITY] = " tgwss, TGWSS"
                it[SettingsKeys.TRAFFIC_MODE] = TrafficMode.PROXY.name
            }
            val model = repository.settings.first()
            assertNull(model.manualEngine)
            assertFalse(model.autoStart)
            assertFalse(model.engineAutoPriority.any { it.name == "TGWSS" })
            val original = dataStore.data.first()
            assertTrue(LegacyEnginePreferencesMigration.shouldMigrate(original))
            val migrated = LegacyEnginePreferencesMigration.migrate(original)
            assertFalse(LegacyEnginePreferencesMigration.shouldMigrate(migrated))
            assertNull(migrated[SettingsKeys.MANUAL_ENGINE])
            assertNull(migrated[SettingsKeys.ENGINE_AUTO_PRIORITY])
            assertEquals(false, migrated[SettingsKeys.AUTO_START])
            assertEquals("PROXY", migrated[SettingsKeys.TRAFFIC_MODE])
            assertEquals(true, migrated[SettingsKeys.ENGINE_CONFIRMATION_REQUIRED])
            dataStore.edit { prefs ->
                prefs.remove(SettingsKeys.MANUAL_ENGINE)
                prefs.remove(SettingsKeys.ENGINE_AUTO_PRIORITY)
                prefs[SettingsKeys.AUTO_START] = false
                prefs[SettingsKeys.ENGINE_CONFIRMATION_REQUIRED] = true
            }
            assertTrue(repository.settings.first().engineConfirmationRequired)
            repository.confirmEngineSelection()
            assertFalse(repository.settings.first().engineConfirmationRequired)
            assertFalse(repository.settings.first().autoStart)
            repository.setAutoStart(true)
            assertTrue(repository.settings.first().autoStart)
        }
    }

    @Test
    fun `confirming retired selection cleans persisted priority without losing active engines`() = runTest {
        for ((priority, expected) in listOf(null to null, "TGWSS" to null, "TGWSS,WARP,FPTN" to "WARP,FPTN")) {
            dataStore.edit { prefs ->
                prefs.clear()
                prefs[SettingsKeys.MANUAL_ENGINE] = "TGWSS"
                prefs[SettingsKeys.ENGINE_CONFIRMATION_REQUIRED] = true
                if (priority != null) prefs[SettingsKeys.ENGINE_AUTO_PRIORITY] = priority
            }

            repository.confirmEngineSelection()

            val saved = dataStore.data.first()
            assertNull(saved[SettingsKeys.MANUAL_ENGINE])
            assertNull(saved[SettingsKeys.ENGINE_CONFIRMATION_REQUIRED])
            assertEquals(expected, saved[SettingsKeys.ENGINE_AUTO_PRIORITY])
            assertFalse(repository.settings.first().engineConfirmationRequired)
        }
    }

    @Test
    fun `unknown manual engine in DataStore falls back to null`() = runTest {
        dataStore.edit { prefs ->
            prefs[SettingsKeys.MANUAL_ENGINE] = "ROGUE"
        }

        assertNull(repository.settings.first().manualEngine)
    }
}
