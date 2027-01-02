package ru.ozero.app.settings

import androidx.datastore.preferences.core.edit
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.settings.ByeDpiUiSettings
import ru.ozero.enginescore.settings.SettingsKeys
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SettingsRepositoryEnginePreferencesTest : SettingsRepositoryFixture() {
    @Test
    fun `guarded URnetwork mirror only writes while its selection is current`() = runTest {
        val engine = DataStoreEngineSettingsRepository(dataStore)
        engine.setUrnetworkCountryCode("DE")

        engine.setUrnetworkCountryCodeIfCurrent("NL") { false }
        assertEquals("DE", dataStore.data.first()[SettingsKeys.URNETWORK_COUNTRY_CODE])
        engine.setUrnetworkCountryCodeIfCurrent(" nl ") { true }
        assertEquals("NL", dataStore.data.first()[SettingsKeys.URNETWORK_COUNTRY_CODE])

        engine.setUrnetworkCountryCode(null)
        engine.setUrnetworkCountryCodeIfCurrent("DE") { false }
        assertNull(dataStore.data.first()[SettingsKeys.URNETWORK_COUNTRY_CODE])
    }

    @Test
    fun `Opera address selection from an outdated region preserves current address`() = runTest {
        repository.setOperaRegion("AS")
        repository.setOperaServerAddress("new.example,192.0.2.9:443")

        assertFalse(repository.setOperaServerAddressForRegion("EU", "old.example,192.0.2.1:443"))
        assertFalse(repository.setOperaServerAddressForRegion("EU", null))
        assertEquals("AS", repository.settings.first().operaRegion)
        assertEquals("new.example,192.0.2.9:443", repository.settings.first().operaServerAddress)

        assertTrue(repository.setOperaServerAddressForRegion("AS", "current.example,192.0.2.2:443"))
        assertEquals("current.example,192.0.2.2:443", repository.settings.first().operaServerAddress)
        assertTrue(repository.setOperaServerAddressForRegion("AS", null))
        assertNull(repository.settings.first().operaServerAddress)
    }

    @Test
    fun `Opera settings persist and invalid stored values use defaults`() = runTest {
        repository.setOperaRegion("AS")
        repository.setOperaSelection("random")
        repository.setOperaServerAddress("example.com,192.0.2.7:443")
        assertEquals("AS", repository.settings.first().operaRegion)
        assertEquals("random", repository.settings.first().operaSelection)
        assertEquals("example.com,192.0.2.7:443", repository.settings.first().operaServerAddress)
        repository.setOperaSelection("first")
        assertNull(repository.settings.first().operaServerAddress)
        repository.setOperaServerAddress("example.com,192.0.2.7:443")
        repository.setOperaRegion("EU")
        assertNull(repository.settings.first().operaServerAddress)
        repository.setOperaServerAddress("example.com,192.0.2.7:443")
        dataStore.edit { prefs ->
            prefs[SettingsKeys.OPERA_REGION] = "bad"
            prefs[SettingsKeys.OPERA_SELECTION] = "bad"
            prefs[SettingsKeys.OPERA_SERVER_ADDRESS] = "not-an-endpoint"
        }
        assertEquals("EU", repository.settings.first().operaRegion)
        assertEquals("fastest", repository.settings.first().operaSelection)
        assertNull(repository.settings.first().operaServerAddress)
    }

    @Test
    fun `urnetwork disabled by default`() = runTest {
        assertFalse(repository.settings.first().urnetworkEnabled)
        assertNull(repository.settings.first().urnetworkJwt)
    }

    @Test
    fun `setUrnetworkEnabled persists toggle`() = runTest {
        repository.setUrnetworkEnabled(true)
        assertTrue(repository.settings.first().urnetworkEnabled)

        repository.setUrnetworkEnabled(false)
        assertFalse(repository.settings.first().urnetworkEnabled)
    }

    @Test
    fun `setUrnetworkJwt stores jwt and null clears it`() = runTest {
        repository.setUrnetworkJwt("my-test-jwt")
        assertEquals("my-test-jwt", repository.settings.first().urnetworkJwt)

        repository.setUrnetworkJwt(null)
        assertNull(repository.settings.first().urnetworkJwt)
    }

    @Test
    fun `byedpi winning args null by default`() = runTest {
        assertNull(repository.settings.first().byedpiWinningArgs)
    }

    @Test
    fun `setByedpiWinningArgs persists и null или blank очищает`() = runTest {
        val customArgs = "-Ku -An -At -o1 -d4+s"
        repository.setByedpiWinningArgs(customArgs)
        assertEquals(customArgs, repository.settings.first().byedpiWinningArgs)

        repository.setByedpiWinningArgs(null)
        assertNull(repository.settings.first().byedpiWinningArgs)

        repository.setByedpiWinningArgs(customArgs)
        assertEquals(customArgs, repository.settings.first().byedpiWinningArgs)

        repository.setByedpiWinningArgs("   ")
        assertNull(
            repository.settings.first().byedpiWinningArgs,
            "Пустые/whitespace args должны очищать override — иначе пользователь сломает byedpi пустым полем.",
        )
    }

    @Test
    fun `setByedpiDefaultAccepted persists boolean`() = runTest {
        assertFalse(repository.settings.first().byedpiDefaultAccepted)
        repository.setByedpiDefaultAccepted(true)
        assertTrue(repository.settings.first().byedpiDefaultAccepted)
        repository.setByedpiDefaultAccepted(false)
        assertFalse(repository.settings.first().byedpiDefaultAccepted)
    }

    @Test
    fun `byedpi ui mode and settings round trip`() = runTest {
        repository.setByedpiUseUiMode(true)
        repository.setByedpiUiSettings(ByeDpiUiSettings.DEFAULT.copy(fakeSni = "front.example.com"))

        val current = repository.settings.first()
        assertTrue(current.byedpiUseUiMode)
        assertEquals("front.example.com", current.byedpiUiSettings.fakeSni)
    }

    @Test
    fun `malformed byedpi ui settings json falls back to defaults`() = runTest {
        dataStore.edit { prefs ->
            prefs[SettingsKeys.BYDPI_UI_SETTINGS_JSON] = "{not-json"
        }

        assertEquals(ByeDpiUiSettings.DEFAULT, repository.settings.first().byedpiUiSettings)
    }

    @Test
    fun `byedpi ui settings raw json tolerates invalid enum and blank oob char`() = runTest {
        dataStore.edit { prefs ->
            prefs[SettingsKeys.BYDPI_UI_SETTINGS_JSON] =
                """{"schemaVersion":1,"desyncMethod":"UNKNOWN","oobChar":""}"""
        }

        val settings = repository.settings.first().byedpiUiSettings
        assertEquals(ByeDpiUiSettings.DEFAULT.desyncMethod, settings.desyncMethod)
        assertEquals(ByeDpiUiSettings.DEFAULT.oobChar, settings.oobChar)
    }
}
