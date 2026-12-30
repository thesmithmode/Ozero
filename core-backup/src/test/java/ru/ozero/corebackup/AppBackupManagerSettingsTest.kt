package ru.ozero.corebackup

import androidx.datastore.preferences.core.edit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.corebackup.AppBackupManagerFixture.FakeFptnStore
import ru.ozero.corebackup.AppBackupManagerFixture.FakePreferencesDataStore
import ru.ozero.enginescore.settings.SettingsKeys

class AppBackupManagerSettingsTest {

    private val fixture = AppBackupManagerFixture()

    @Test
    fun `Opera settings survive export and import`() = runTest {
        fixture.ozeroDs.edit { prefs ->
            prefs[SettingsKeys.OPERA_REGION] = "AS"
            prefs[SettingsKeys.OPERA_SELECTION] = "random"
            prefs[SettingsKeys.OPERA_SERVER_ADDRESS] = "example.com,192.0.2.7:443"
            prefs[SettingsKeys.OPERA_AUTO_ENABLED] = true
        }
        val exported = fixture.manager.export()
        assertEquals("AS", exported.settings.operaRegion)
        assertEquals("random", exported.settings.operaSelection)
        assertEquals("example.com,192.0.2.7:443", exported.settings.operaServerAddress)
        assertEquals(true, exported.settings.operaAutoEnabled)
        fixture.ozeroDs.edit { prefs ->
            prefs.remove(SettingsKeys.OPERA_REGION)
            prefs.remove(SettingsKeys.OPERA_SELECTION)
            prefs.remove(SettingsKeys.OPERA_SERVER_ADDRESS)
            prefs.remove(SettingsKeys.OPERA_AUTO_ENABLED)
        }
        fixture.manager.import(exported)
        assertEquals("AS", fixture.ozeroDs.data.first()[SettingsKeys.OPERA_REGION])
        assertEquals("random", fixture.ozeroDs.data.first()[SettingsKeys.OPERA_SELECTION])
        assertEquals("example.com,192.0.2.7:443", fixture.ozeroDs.data.first()[SettingsKeys.OPERA_SERVER_ADDRESS])
        assertEquals(true, fixture.ozeroDs.data.first()[SettingsKeys.OPERA_AUTO_ENABLED])
        assertNull(fixture.manager.export(setOf(BackupCategory.WARP)).settings.operaRegion)
        assertNull(fixture.manager.export(setOf(BackupCategory.WARP)).settings.operaAutoEnabled)

        fixture.ozeroDs.edit { prefs -> prefs.remove(SettingsKeys.OPERA_SERVER_ADDRESS) }
        val automaticBackup = fixture.manager.export()
        fixture.ozeroDs.edit { prefs ->
            prefs[SettingsKeys.OPERA_SERVER_ADDRESS] = "example.com,192.0.2.7:443"
        }
        fixture.manager.import(automaticBackup)
        assertNull(fixture.ozeroDs.data.first()[SettingsKeys.OPERA_SERVER_ADDRESS])
    }

    @Test
    fun `export — настройки из DataStore попадают в backup`() = runTest {
        fixture.ozeroDs.edit { prefs ->
            prefs[SettingsKeys.SPLIT_MODE] = "per_app"
            prefs[SettingsKeys.IPV6_ENABLED] = true
            prefs[SettingsKeys.MANUAL_ENGINE] = "byedpi"
            prefs[SettingsKeys.UI_LOCALE_TAG] = "ru"
            prefs[SettingsKeys.ENGINE_AUTO_PRIORITY] = "warp,byedpi,urnetwork"
            prefs[SettingsKeys.TRAFFIC_MODE] = "PROXY"
            prefs[SettingsKeys.BYDPI_USE_UI_MODE] = true
            prefs[SettingsKeys.BYDPI_UI_SETTINGS_JSON] = """{"a":1}"""
            prefs[SettingsKeys.URNETWORK_COUNTRY_CODE] = "DE"
        }

        val data = fixture.manager.export()
        assertEquals("per_app", data.settings.splitMode)
        assertEquals(true, data.settings.ipv6Enabled)
        assertEquals("byedpi", data.settings.manualEngine)
        assertEquals("ru", data.settings.uiLocaleTag)
        assertEquals("warp,byedpi,urnetwork", data.settings.engineAutoPriority)
        assertEquals("PROXY", data.settings.trafficMode)
        assertEquals(true, data.settings.bydpiUseUiMode)
        assertEquals("""{"a":1}""", data.settings.bydpiUiSettingsJson)
        assertEquals("DE", data.settings.urnetworkCountryCode)
        assertNull(data.settings.fptnToken)
    }

    @Test
    fun `engine confirmation survives serialization only for selected general settings`() = runTest {
        val general = setOf(BackupCategory.GENERAL_SETTINGS)
        assertNull(fixture.manager.export(general).settings.engineConfirmationRequired)
        fixture.ozeroDs.edit { prefs ->
            prefs[SettingsKeys.ENGINE_CONFIRMATION_REQUIRED] = true
            prefs[SettingsKeys.AUTO_START] = false
        }
        val partial = fixture.manager.export(setOf(BackupCategory.DNS_HOSTS))
        assertNull(partial.settings.engineConfirmationRequired)
        val archive = AppBackupSerializer.serializeEncrypted(fixture.manager.export(general))
        val backup = AppBackupSerializer.deserializeAuto(archive)
        val confirmationOnly = backup.copy(settings = backup.settings.copy(autoStart = null))
        assertEquals(general, BackupCategory.availableIn(confirmationOnly))
        val clean = FakePreferencesDataStore()
        val importer = AppBackupManager(clean, fixture.warpStore, fixture.urnStore, fixture.splitDao)
        importer.import(backup, setOf(BackupCategory.DNS_HOSTS))
        assertNull(clean.data.first()[SettingsKeys.ENGINE_CONFIRMATION_REQUIRED])
        importer.import(backup, general)
        assertEquals(true, clean.data.first()[SettingsKeys.ENGINE_CONFIRMATION_REQUIRED])
        assertEquals(false, clean.data.first()[SettingsKeys.AUTO_START])
        val forged = backup.settings.copy(engineConfirmationRequired = false, autoStart = true)
        importer.import(backup.copy(settings = forged), general)
        assertEquals(true, clean.data.first()[SettingsKeys.ENGINE_CONFIRMATION_REQUIRED])
        assertEquals(false, clean.data.first()[SettingsKeys.AUTO_START])
    }

    @Test
    fun `legacy Telegram backup preserves proxy mode and surviving priority without autostart`() = runTest {
        fixture.ozeroDs.edit { prefs ->
            prefs[SettingsKeys.MANUAL_ENGINE] = "TGWSS"
            prefs[SettingsKeys.AUTO_START] = true
            prefs[SettingsKeys.TRAFFIC_MODE] = "PROXY"
            prefs[SettingsKeys.ENGINE_AUTO_PRIORITY] = "WARP,TGWSS,FPTN"
        }
        val exported = fixture.manager.export(setOf(BackupCategory.GENERAL_SETTINGS))
        assertNull(exported.settings.manualEngine)
        assertEquals(true, exported.settings.engineConfirmationRequired)
        assertEquals(false, exported.settings.autoStart)
        assertEquals("PROXY", exported.settings.trafficMode)
        assertEquals("WARP,FPTN", exported.settings.engineAutoPriority)
        fixture.ozeroDs.edit { prefs ->
            prefs[SettingsKeys.MANUAL_ENGINE] = "WARP"
            prefs[SettingsKeys.TRAFFIC_MODE] = "TUN"
        }
        val legacy = exported.settings.copy(
            manualEngine = " tGwSs ", autoStart = true, engineAutoPriority = "TGWSS,WARP",
        )
        fixture.manager.import(exported.copy(settings = legacy), setOf(BackupCategory.GENERAL_SETTINGS))
        val restored = fixture.ozeroDs.data.first()
        assertNull(restored[SettingsKeys.MANUAL_ENGINE])
        assertEquals(false, restored[SettingsKeys.AUTO_START])
        assertEquals("WARP", restored[SettingsKeys.ENGINE_AUTO_PRIORITY])
        assertEquals(true, restored[SettingsKeys.ENGINE_CONFIRMATION_REQUIRED])
        assertEquals("PROXY", restored[SettingsKeys.TRAFFIC_MODE])
    }

    @Test
    fun `export and import — FPTN token сохраняется в backup`() = runTest {
        fixture.fptnStore.inject { it.copy(token = "fptn:secret-token") }
        val exported = fixture.manager.export()
        assertEquals("fptn:secret-token", exported.settings.fptnToken)

        val importedStore = FakeFptnStore()
        val importedManager = AppBackupManager(
            fixture.ozeroDs,
            fixture.warpStore,
            fixture.urnStore,
            fixture.splitDao,
            importedStore,
        )
        importedManager.import(exported)
        assertEquals("fptn:secret-token", importedStore.currentConfig().token)
    }

    @Test
    fun `export categories preserve dns byedpi and general settings independently`() = runTest {
        fixture.ozeroDs.edit { prefs ->
            prefs[SettingsKeys.SPLIT_MODE] = "per_app"
            prefs[SettingsKeys.IPV6_ENABLED] = false
            prefs[SettingsKeys.AUTO_START] = true
            prefs[SettingsKeys.MANUAL_ENGINE] = "warp"
            prefs[SettingsKeys.APP_MODE] = "VPN"
            prefs[SettingsKeys.BYDPI_WINNING_ARGS] = "--split"
            prefs[SettingsKeys.BYDPI_USE_UI_MODE] = false
            prefs[SettingsKeys.BYDPI_UI_SETTINGS_JSON] = "{}"
            prefs[SettingsKeys.BYDPI_DEFAULT_ACCEPTED] = true
            prefs[SettingsKeys.CUSTOM_DNS_SERVERS] = "9.9.9.9"
            prefs[SettingsKeys.HOSTS_MODE] = "CUSTOM"
            prefs[SettingsKeys.HOSTS_LIST] = "127.0.0.1 example.test"
            prefs[SettingsKeys.URNETWORK_ENABLED] = true
            prefs[SettingsKeys.URNETWORK_JWT] = "legacy-jwt"
            prefs[SettingsKeys.URNETWORK_COUNTRY_CODE] = "PL"
        }
        fixture.fptnStore.inject { it.copy(token = " ") }

        val data = fixture.manager.export(
            setOf(
                BackupCategory.GENERAL_SETTINGS,
                BackupCategory.DNS_HOSTS,
                BackupCategory.BYEDPI,
            ),
        )

        assertNull(data.settings.splitMode)
        assertEquals(false, data.settings.ipv6Enabled)
        assertEquals(true, data.settings.autoStart)
        assertEquals("warp", data.settings.manualEngine)
        assertEquals("VPN", data.settings.appMode)
        assertEquals("--split", data.settings.bydpiWinningArgs)
        assertEquals(false, data.settings.bydpiUseUiMode)
        assertEquals("{}", data.settings.bydpiUiSettingsJson)
        assertEquals(true, data.settings.bydpiDefaultAccepted)
        assertEquals("9.9.9.9", data.settings.customDnsServers)
        assertEquals("CUSTOM", data.settings.hostsMode)
        assertEquals("127.0.0.1 example.test", data.settings.hostsList)
        assertNull(data.settings.urnetworkEnabled)
        assertNull(data.settings.urnetworkJwt)
        assertNull(data.settings.urnetworkCountryCode)
        assertNull(data.settings.fptnToken)
        assertEquals(BackupUrnetwork(), data.urnetwork)
    }

    @Test
    fun `import — настройки записываются в DataStore`() = runTest {
        val data = fixture.makeMinimalBackup().copy(
            settings = BackupSettings(
                splitMode = "global", ipv6Enabled = false, autoStart = true,
                manualEngine = "warp", bydpiWinningArgs = "--test",
                urnetworkEnabled = null, urnetworkJwt = null,
                customDnsServers = null, hostsMode = null, hostsList = null,
                uiLocaleTag = "en", appMode = null,
                engineAutoPriority = "urnetwork,warp,byedpi",
                trafficMode = "PROXY",
                bydpiUseUiMode = true, bydpiUiSettingsJson = """{"k":"v"}""",
                bydpiDefaultAccepted = true, urnetworkCountryCode = "FR",
            ),
        )
        fixture.manager.import(data)

        val prefs = fixture.ozeroDs.data.first()
        assertEquals("global", prefs[SettingsKeys.SPLIT_MODE])
        assertEquals(false, prefs[SettingsKeys.IPV6_ENABLED])
        assertEquals(true, prefs[SettingsKeys.AUTO_START])
        assertEquals("warp", prefs[SettingsKeys.MANUAL_ENGINE])
        assertEquals("en", prefs[SettingsKeys.UI_LOCALE_TAG])
        assertEquals("urnetwork,warp,byedpi", prefs[SettingsKeys.ENGINE_AUTO_PRIORITY])
        assertEquals("PROXY", prefs[SettingsKeys.TRAFFIC_MODE])
        assertEquals(true, prefs[SettingsKeys.BYDPI_USE_UI_MODE])
        assertEquals("""{"k":"v"}""", prefs[SettingsKeys.BYDPI_UI_SETTINGS_JSON])
        assertEquals(true, prefs[SettingsKeys.BYDPI_DEFAULT_ACCEPTED])
        assertEquals("FR", prefs[SettingsKeys.URNETWORK_COUNTRY_CODE])
    }

    @Test
    fun `legacy removed engine backup cannot enable autostart and preserves DNS settings`() = runTest {
        fixture.ozeroDs.edit {
            it[SettingsKeys.MANUAL_ENGINE] = "WARP"
            it[SettingsKeys.AUTO_START] = true
        }
        val settings = fixture.makeMinimalBackup().settings.copy(
            manualEngine = "MASTERDNS",
            autoStart = true,
            engineAutoPriority = "MASTERDNS,WARP,FPTN",
            ipv6Enabled = true,
            customDnsServers = "1.1.1.1",
        )
        fixture.manager.import(fixture.makeMinimalBackup().copy(settings = settings))

        val prefs = fixture.ozeroDs.data.first()
        assertNull(prefs[SettingsKeys.MANUAL_ENGINE])
        assertEquals(false, prefs[SettingsKeys.AUTO_START])
        assertEquals("WARP,FPTN", prefs[SettingsKeys.ENGINE_AUTO_PRIORITY])
        assertEquals(true, prefs[SettingsKeys.IPV6_ENABLED])
        assertEquals("1.1.1.1", prefs[SettingsKeys.CUSTOM_DNS_SERVERS])
    }

    @Test
    fun `export removes obsolete engine selection and priority`() = runTest {
        fixture.ozeroDs.edit {
            it[SettingsKeys.MANUAL_ENGINE] = "MASTERDNS"
            it[SettingsKeys.AUTO_START] = true
            it[SettingsKeys.ENGINE_AUTO_PRIORITY] = "MASTERDNS,WARP"
        }

        val settings = fixture.manager.export(setOf(BackupCategory.GENERAL_SETTINGS)).settings
        assertNull(settings.manualEngine)
        assertEquals(false, settings.autoStart)
        assertEquals("WARP", settings.engineAutoPriority)
    }

    @Test
    fun `import — null настройки не перезаписывают DataStore`() = runTest {
        fixture.ozeroDs.edit { it[SettingsKeys.SPLIT_MODE] = "existing" }
        fixture.manager.import(fixture.makeMinimalBackup())
        assertEquals("existing", fixture.ozeroDs.data.first()[SettingsKeys.SPLIT_MODE])
    }

    @Test
    fun `import categories restore only dns and byedpi preferences when requested`() = runTest {
        fixture.ozeroDs.edit { prefs ->
            prefs[SettingsKeys.SPLIT_MODE] = "existing"
            prefs[SettingsKeys.CUSTOM_DNS_SERVERS] = "1.1.1.1"
            prefs[SettingsKeys.BYDPI_WINNING_ARGS] = "--old"
        }
        val data = fixture.makeMinimalBackup().copy(
            settings = BackupSettings(
                splitMode = "new-general",
                ipv6Enabled = true,
                autoStart = true,
                manualEngine = "warp",
                bydpiWinningArgs = "--new",
                urnetworkEnabled = true,
                urnetworkJwt = "urn",
                customDnsServers = "9.9.9.9",
                hostsMode = "CUSTOM",
                hostsList = "127.0.0.1 example.test",
                uiLocaleTag = "en",
                appMode = "VPN",
                bydpiUseUiMode = false,
                bydpiUiSettingsJson = "{}",
                bydpiDefaultAccepted = true,
                urnetworkCountryCode = "DE",
            ),
        )

        fixture.manager.import(data, setOf(BackupCategory.DNS_HOSTS, BackupCategory.BYEDPI))
        val prefs = fixture.ozeroDs.data.first()

        assertEquals("existing", prefs[SettingsKeys.SPLIT_MODE])
        assertEquals("9.9.9.9", prefs[SettingsKeys.CUSTOM_DNS_SERVERS])
        assertEquals("CUSTOM", prefs[SettingsKeys.HOSTS_MODE])
        assertEquals("127.0.0.1 example.test", prefs[SettingsKeys.HOSTS_LIST])
        assertEquals("--new", prefs[SettingsKeys.BYDPI_WINNING_ARGS])
        assertEquals(false, prefs[SettingsKeys.BYDPI_USE_UI_MODE])
        assertEquals("{}", prefs[SettingsKeys.BYDPI_UI_SETTINGS_JSON])
        assertEquals(true, prefs[SettingsKeys.BYDPI_DEFAULT_ACCEPTED])
        assertNull(prefs[SettingsKeys.URNETWORK_ENABLED])
    }

    @Test
    fun `import general settings restores fptn token only when category is selected`() = runTest {
        val data = fixture.makeMinimalBackup().copy(
            settings = BackupSettings(
                splitMode = "global",
                ipv6Enabled = false,
                autoStart = true,
                manualEngine = "fptn",
                bydpiWinningArgs = "--ignored",
                urnetworkEnabled = true,
                urnetworkJwt = "ignored",
                customDnsServers = "ignored",
                hostsMode = "ignored",
                hostsList = "ignored",
                uiLocaleTag = "en",
                appMode = "VPN",
                fptnToken = "persisted-token",
            ),
        )

        fixture.manager.import(data, setOf(BackupCategory.DNS_HOSTS))
        assertEquals("", fixture.fptnStore.currentConfig().token)

        fixture.manager.import(data, setOf(BackupCategory.GENERAL_SETTINGS))

        val prefs = fixture.ozeroDs.data.first()
        assertNull(prefs[SettingsKeys.SPLIT_MODE])
        assertEquals("fptn", prefs[SettingsKeys.MANUAL_ENGINE])
        assertEquals("persisted-token", fixture.fptnStore.currentConfig().token)
        assertEquals("ignored", prefs[SettingsKeys.CUSTOM_DNS_SERVERS])
        assertNull(prefs[SettingsKeys.URNETWORK_ENABLED])
    }

    @Test
    fun `import general settings ignores blank fptn token`() = runTest {
        fixture.fptnStore.inject { it.copy(token = "existing-token") }
        fixture.manager.import(
            fixture.makeMinimalBackup().copy(
                settings = BackupSettings(
                    splitMode = null,
                    ipv6Enabled = null,
                    autoStart = null,
                    manualEngine = null,
                    bydpiWinningArgs = null,
                    urnetworkEnabled = null,
                    urnetworkJwt = null,
                    customDnsServers = null,
                    hostsMode = null,
                    hostsList = null,
                    uiLocaleTag = null,
                    appMode = null,
                    fptnToken = " ",
                ),
            ),
        )

        assertEquals("existing-token", fixture.fptnStore.currentConfig().token)
    }

    @Test
    fun `export — killswitchEnabled НЕ попадает в backup (намеренно per-device)`() = runTest {
        fixture.ozeroDs.edit { it[SettingsKeys.KILLSWITCH_ENABLED] = true }
        val data = fixture.manager.export()
        val json = AppBackupSerializer.serialize(data)
        assertFalse(
            json.contains("killswitch", ignoreCase = true),
            "killswitchEnabled — per-device kill switch, намеренно не сериализуется в backup " +
                "(project_killswitch_no_backup). Регрессия = restore включает kill switch на другом устройстве",
        )
    }

    @Test
    fun `import — killswitchEnabled в DataStore не перетирается backup'ом`() = runTest {
        fixture.ozeroDs.edit { it[SettingsKeys.KILLSWITCH_ENABLED] = true }
        fixture.manager.import(fixture.makeMinimalBackup())
        assertEquals(
            true,
            fixture.ozeroDs.data.first()[SettingsKeys.KILLSWITCH_ENABLED],
            "import не должен трогать KILLSWITCH_ENABLED — он намеренно вне backup-контракта",
        )
    }
}
