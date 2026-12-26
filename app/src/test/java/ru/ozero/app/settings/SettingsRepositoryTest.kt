package ru.ozero.app.settings

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.settings.AppMode
import ru.ozero.enginescore.settings.AutoStartGateway
import ru.ozero.enginescore.settings.ByeDpiUiSettings
import ru.ozero.enginescore.settings.SettingsKeys
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.SettingsRepository
import ru.ozero.enginescore.settings.SplitTunnelMode
import ru.ozero.enginescore.settings.TrafficMode
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SettingsRepositoryTest {

    @TempDir
    lateinit var tmpDir: File

    private lateinit var scope: CoroutineScope
    private lateinit var dataStore: DataStore<Preferences>
    private lateinit var autoStartGateway: FakeAutoStartGateway
    private lateinit var repository: SettingsRepository

    @BeforeEach
    fun setUp() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        dataStore = PreferenceDataStoreFactory.create(
            scope = scope,
            produceFile = { File(tmpDir, "settings.preferences_pb") },
        )
        autoStartGateway = FakeAutoStartGateway()
        repository = SettingsRepositoryImpl(dataStore, autoStartGateway)
    }

    @AfterEach
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun `confirming a retired selection with missing or obsolete priorities preserves default order`() = runTest {
        for (priority in listOf(null, "MASTERDNS, masterdns ")) {
            dataStore.edit { prefs ->
                prefs[SettingsKeys.MANUAL_ENGINE] = "MASTERDNS"
                prefs[SettingsKeys.ENGINE_CONFIRMATION_REQUIRED] = true
                if (priority != null) prefs[SettingsKeys.ENGINE_AUTO_PRIORITY] = priority
            }
            repository.confirmEngineSelection()
            val prefs = dataStore.data.first()
            assertNull(prefs[SettingsKeys.MANUAL_ENGINE])
            assertNull(prefs[SettingsKeys.ENGINE_AUTO_PRIORITY])
            assertNull(prefs[SettingsKeys.ENGINE_CONFIRMATION_REQUIRED])
            assertEquals(SettingsModel.DEFAULT_ENGINE_AUTO_PRIORITY, repository.settings.first().engineAutoPriority)
            assertTrue(autoStartGateway.invocations.isEmpty())
        }
    }

    @Test
    fun `emits defaults when DataStore is empty`() = runTest {
        val current = repository.settings.first()

        assertEquals(SettingsModel.DEFAULT, current)
        assertEquals(SplitTunnelMode.ALL, current.splitMode)
        assertFalse(current.ipv6Enabled)
        assertFalse(current.autoStart)
        assertEquals(TrafficMode.TUN, current.trafficMode)
        assertNull(current.manualEngine)
    }

    @Test
    fun `legacy MASQUE preference survives changing manual engine before transport is saved`() = runTest {
        dataStore.edit { it[SettingsKeys.MANUAL_ENGINE] = EngineId.MASQUE.name }
        assertEquals(EngineId.MASQUE, repository.settings.first().warpTransport)

        repository.setManualEngine(EngineId.FPTN)

        assertEquals(EngineId.MASQUE, repository.settings.first().warpTransport)
        assertEquals(EngineId.MASQUE.name, dataStore.data.first()[SettingsKeys.WARP_TRANSPORT])
    }

    @Test
    fun `first manual MASQUE choice survives Auto and invalid transport updates`() = runTest {
        repository.setManualEngine(EngineId.MASQUE)
        assertEquals(EngineId.MASQUE.name, dataStore.data.first()[SettingsKeys.WARP_TRANSPORT])
        repository.setManualEngine(null)
        assertFailsWith<IllegalArgumentException> { repository.setWarpTransport(EngineId.FPTN) }
        val saved = repository.settings.first()
        assertNull(saved.manualEngine)
        assertEquals(EngineId.MASQUE, saved.warpTransport)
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
    fun `setSplitMode persists and emits new value`() = runTest {
        repository.setSplitMode(SplitTunnelMode.BYPASS_LAN)

        val current = repository.settings.first()
        assertEquals(SplitTunnelMode.BYPASS_LAN, current.splitMode)
    }

    @Test
    fun `setSplitMode allowlist and blocklist round-trip`() = runTest {
        repository.setSplitMode(SplitTunnelMode.ALLOWLIST)
        assertEquals(SplitTunnelMode.ALLOWLIST, repository.settings.first().splitMode)

        repository.setSplitMode(SplitTunnelMode.BLOCKLIST)
        assertEquals(SplitTunnelMode.BLOCKLIST, repository.settings.first().splitMode)
    }

    @Test
    fun `routing config size is measured in UTF-8 bytes and rejected updates preserve the previous value`() = runTest {
        val maximum = "é".repeat(262_144)
        repository.setRoutingConfigJson(maximum)
        assertEquals(maximum, repository.settings.first().routingConfigJson)
        assertFailsWith<IllegalArgumentException> { repository.setRoutingConfigJson(maximum + "x") }
        assertEquals(maximum, repository.settings.first().routingConfigJson)
        repository.setRoutingConfigJson(null)
        assertNull(repository.settings.first().routingConfigJson)
        assertNull(dataStore.data.first()[SettingsKeys.ROUTING_CONFIG_JSON])
    }

    @Test
    fun `priority containing only disallowed engines falls back without enabling Opera`() = runTest {
        repository.setEngineAutoPriority(listOf(EngineId.OPERA, EngineId.OPERA))
        assertNull(dataStore.data.first()[SettingsKeys.ENGINE_AUTO_PRIORITY])
        assertEquals(SettingsModel.DEFAULT_ENGINE_AUTO_PRIORITY, repository.settings.first().engineAutoPriority)
        dataStore.edit { it[SettingsKeys.ENGINE_AUTO_PRIORITY] = " TGWSS,OPERA,TGWSS " }
        assertEquals(SettingsModel.DEFAULT_ENGINE_AUTO_PRIORITY, repository.settings.first().engineAutoPriority)
    }

    @Test
    fun `setIpv6Enabled persists toggle`() = runTest {
        repository.setIpv6Enabled(true)
        assertTrue(repository.settings.first().ipv6Enabled)

        repository.setIpv6Enabled(false)
        assertFalse(repository.settings.first().ipv6Enabled)
    }

    @Test
    fun `setAutoStart persists toggle and notifies gateway`() = runTest {
        repository.setAutoStart(true)

        assertTrue(repository.settings.first().autoStart)
        assertEquals(listOf(true), autoStartGateway.invocations)

        repository.setAutoStart(false)
        assertFalse(repository.settings.first().autoStart)
        assertEquals(listOf(true, false), autoStartGateway.invocations)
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
    fun `setTrafficMode persists PROXY and round-trips back to TUN`() = runTest {
        repository.setTrafficMode(TrafficMode.PROXY)
        assertEquals(TrafficMode.PROXY, repository.settings.first().trafficMode)

        repository.setTrafficMode(TrafficMode.TUN)
        assertEquals(TrafficMode.TUN, repository.settings.first().trafficMode)
    }

    @Test
    fun `unknown traffic mode in DataStore falls back to TUN`() = runTest {
        dataStore.edit { prefs ->
            prefs[SettingsKeys.TRAFFIC_MODE] = "WIRELESS"
        }

        assertEquals(TrafficMode.TUN, repository.settings.first().trafficMode)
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
    fun `Opera automatic routing requires explicit consent even for legacy priorities`() = runTest {
        assertFalse(EngineId.OPERA in repository.settings.first().engineAutoPriority)
        dataStore.edit { it[SettingsKeys.ENGINE_AUTO_PRIORITY] = "OPERA,WARP" }
        assertFalse(EngineId.OPERA in repository.settings.first().engineAutoPriority)
        repository.setEngineAutoPriority(listOf(EngineId.OPERA, EngineId.WARP))
        assertFalse(EngineId.OPERA in repository.settings.first().engineAutoPriority)
        repository.setOperaAutoEnabled(true)
        assertEquals(EngineId.OPERA, repository.settings.first().engineAutoPriority.last())
        repository.setEngineAutoPriority(listOf(EngineId.OPERA, EngineId.WARP))
        assertEquals(EngineId.OPERA, repository.settings.first().engineAutoPriority.first())
        repository.setOperaAutoEnabled(true)
        assertEquals(EngineId.OPERA, repository.settings.first().engineAutoPriority.first())
        repository.setOperaAutoEnabled(false)
        assertFalse(EngineId.OPERA in repository.settings.first().engineAutoPriority)
        assertEquals(false, dataStore.data.first()[SettingsKeys.OPERA_AUTO_ENABLED])
        repository.setManualEngine(EngineId.OPERA)
        assertEquals(EngineId.OPERA, repository.settings.first().manualEngine)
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
    fun `unknown split mode in DataStore falls back to default`() = runTest {
        dataStore.edit { prefs ->
            prefs[SettingsKeys.SPLIT_MODE] = "NOT_A_MODE"
        }

        val current = repository.settings.first()
        assertEquals(SettingsModel.DEFAULT_SPLIT_MODE, current.splitMode)
    }

    @Test
    fun `unknown manual engine in DataStore falls back to null`() = runTest {
        dataStore.edit { prefs ->
            prefs[SettingsKeys.MANUAL_ENGINE] = "ROGUE"
        }

        assertNull(repository.settings.first().manualEngine)
    }

    @Test
    fun `engineAutoPriority defaults include gfVPN and exclude opt in and Telegram engines`() = runTest {
        val current = repository.settings.first()
        assertEquals(
            listOf(
                EngineId.WARP, EngineId.URNETWORK, EngineId.BYEDPI,
                EngineId.SINGBOX, EngineId.FPTN,
                EngineId.MASQUE, EngineId.GFVPN,
            ),
            current.engineAutoPriority,
        )
    }

    @Test
    fun `setEngineAutoPriority сохраняет CSV и читается обратно с reconcile`() = runTest {
        repository.setEngineAutoPriority(listOf(EngineId.WARP, EngineId.URNETWORK, EngineId.BYEDPI))
        assertEquals(
            listOf(
                EngineId.WARP, EngineId.URNETWORK, EngineId.BYEDPI,
                EngineId.SINGBOX, EngineId.FPTN,
                EngineId.MASQUE, EngineId.GFVPN,
            ),
            repository.settings.first().engineAutoPriority,
        )
    }

    @Test
    fun `setEngineAutoPriority дедуплицирует и reconcile добавляет недостающие`() = runTest {
        repository.setEngineAutoPriority(
            listOf(
                EngineId.BYEDPI, EngineId.FPTN, EngineId.BYEDPI, EngineId.WARP,
            ),
        )
        assertEquals(
            listOf(
                EngineId.BYEDPI, EngineId.FPTN, EngineId.WARP,
                EngineId.URNETWORK, EngineId.SINGBOX,
                EngineId.MASQUE, EngineId.GFVPN,
            ),
            repository.settings.first().engineAutoPriority,
        )
    }

    @Test
    fun `setEngineAutoPriority с пустым списком возвращает default`() = runTest {
        repository.setEngineAutoPriority(emptyList())
        assertEquals(
            SettingsModel.DEFAULT_ENGINE_AUTO_PRIORITY,
            repository.settings.first().engineAutoPriority,
        )
    }

    @Test
    fun `engineAutoPriority с unknown id в CSV падает на default`() = runTest {
        dataStore.edit { prefs ->
            prefs[SettingsKeys.ENGINE_AUTO_PRIORITY] = "ROGUE,NOPE"
        }
        assertEquals(
            SettingsModel.DEFAULT_ENGINE_AUTO_PRIORITY,
            repository.settings.first().engineAutoPriority,
        )
    }

    @Test
    fun `enabled Opera remains available when stored priority is absent or unusable`() = runTest {
        dataStore.edit { prefs ->
            prefs[SettingsKeys.OPERA_AUTO_ENABLED] = true
            prefs.remove(SettingsKeys.ENGINE_AUTO_PRIORITY)
        }
        val defaults = SettingsModel.DEFAULT_ENGINE_AUTO_PRIORITY + EngineId.OPERA
        assertEquals(defaults, repository.settings.first().engineAutoPriority)

        dataStore.edit { prefs -> prefs[SettingsKeys.ENGINE_AUTO_PRIORITY] = "unknown,TGWSS" }
        assertEquals(defaults, repository.settings.first().engineAutoPriority)

        dataStore.edit { prefs -> prefs[SettingsKeys.ENGINE_AUTO_PRIORITY] = "WARP,unknown,WARP,BYEDPI" }
        val priority = repository.settings.first().engineAutoPriority
        assertEquals(listOf(EngineId.WARP, EngineId.BYEDPI), priority.take(2))
        assertTrue(EngineId.OPERA in priority)
        assertFalse(priority.any { it.name == "TGWSS" })
        assertEquals(priority.size, priority.distinct().size)
    }

    @Test
    fun `engineAutoPriority CSV с trim spaces и reconcile`() = runTest {
        dataStore.edit { prefs ->
            prefs[SettingsKeys.ENGINE_AUTO_PRIORITY] = " WARP , BYEDPI "
        }
        assertEquals(
            listOf(
                EngineId.WARP, EngineId.BYEDPI, EngineId.URNETWORK,
                EngineId.SINGBOX, EngineId.FPTN,
                EngineId.MASQUE, EngineId.GFVPN,
            ),
            repository.settings.first().engineAutoPriority,
        )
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

    @Test
    fun `uiLocaleTag default null`() = runTest {
        assertNull(repository.settings.first().uiLocaleTag)
    }

    @Test
    fun `setUiLocaleTag persists tag`() = runTest {
        repository.setUiLocaleTag("ru")
        assertEquals("ru", repository.settings.first().uiLocaleTag)
        repository.setUiLocaleTag("zh-CN")
        assertEquals("zh-CN", repository.settings.first().uiLocaleTag)
    }

    @Test
    fun `setUiLocaleTag null clears`() = runTest {
        repository.setUiLocaleTag("en")
        repository.setUiLocaleTag(null)
        assertNull(repository.settings.first().uiLocaleTag)
    }

    @Test
    fun `setUiLocaleTag blank clears`() = runTest {
        repository.setUiLocaleTag("en")
        repository.setUiLocaleTag("   ")
        assertNull(repository.settings.first().uiLocaleTag)
    }

    @Test
    fun `appMode default is SIMPLE`() = runTest {
        assertEquals(AppMode.SIMPLE, repository.settings.first().appMode)
    }

    @Test
    fun `setAppMode persists EXPERT and round-trips back to SIMPLE`() = runTest {
        repository.setAppMode(AppMode.EXPERT)
        assertEquals(AppMode.EXPERT, repository.settings.first().appMode)

        repository.setAppMode(AppMode.SIMPLE)
        assertEquals(AppMode.SIMPLE, repository.settings.first().appMode)
    }

    @Test
    fun `unknown app mode in DataStore falls back to SIMPLE`() = runTest {
        dataStore.edit { prefs ->
            prefs[SettingsKeys.APP_MODE] = "UNKNOWN_MODE"
        }
        assertEquals(AppMode.SIMPLE, repository.settings.first().appMode)
    }

    @Test
    fun `alwaysOnBannerDismissed false by default`() = runTest {
        assertFalse(repository.settings.first().alwaysOnBannerDismissed)
    }

    @Test
    fun `setAlwaysOnBannerDismissed persists toggle`() = runTest {
        repository.setAlwaysOnBannerDismissed(true)
        assertTrue(repository.settings.first().alwaysOnBannerDismissed)

        repository.setAlwaysOnBannerDismissed(false)
        assertFalse(repository.settings.first().alwaysOnBannerDismissed)
    }

    @Test
    fun `alwaysOnBannerDismissed reads from DataStore key directly`() = runTest {
        dataStore.edit { prefs ->
            prefs[SettingsKeys.ALWAYS_ON_BANNER_DISMISSED] = true
        }
        assertTrue(repository.settings.first().alwaysOnBannerDismissed)
    }

    @Test
    fun `setKillswitchEnabled persists toggle`() = runTest {
        repository.setKillswitchEnabled(true)
        assertTrue(repository.settings.first().killswitchEnabled)

        repository.setKillswitchEnabled(false)
        assertFalse(repository.settings.first().killswitchEnabled)
    }

    private class FakeAutoStartGateway : AutoStartGateway {
        val invocations = mutableListOf<Boolean>()

        override fun setAutoStart(enabled: Boolean) {
            invocations += enabled
        }
    }
}
