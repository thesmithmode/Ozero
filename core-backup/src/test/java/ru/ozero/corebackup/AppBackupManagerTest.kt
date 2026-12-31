package ru.ozero.corebackup

import androidx.datastore.preferences.core.edit
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import java.time.Instant
import java.util.TimeZone
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.ResourceLock
import ru.ozero.corebackup.AppBackupManagerFixture.FakeFptnStore
import ru.ozero.corebackup.AppBackupManagerFixture.FakePreferencesDataStore
import ru.ozero.corebackup.AppBackupManagerFixture.FakeSplitRuleDao
import ru.ozero.corebackup.AppBackupManagerFixture.FakeStrategyBackupProvider
import ru.ozero.corebackup.AppBackupManagerFixture.FakeUrnetworkStore
import ru.ozero.corebackup.AppBackupManagerFixture.FakeWarpSlotStore
import ru.ozero.corestorage.entity.AppSplitRule
import ru.ozero.enginemasque.MasqueProfile
import ru.ozero.enginemasque.MasqueProfileStore
import ru.ozero.enginemasque.MasqueSettings
import ru.ozero.enginemasque.MasqueTransport
import ru.ozero.enginescore.settings.SettingsKeys
import ru.ozero.engineurnetwork.UrnetworkLocationSelection

class AppBackupManagerTest {

    private val fixture = AppBackupManagerFixture()

    @Test
    @ResourceLock("java.util.TimeZone.default")
    fun exportedTimeNamesTheActualUtcInstantOutsideTheUtcZone() = runTest {
        val previous = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("GMT+09:00"))
            val before = Instant.now().epochSecond
            val stamp = fixture.manager.export(setOf(BackupCategory.GENERAL_SETTINGS)).exportedAt
            val after = Instant.now().epochSecond
            assertTrue(Instant.parse(stamp).epochSecond in before..after)
        } finally {
            TimeZone.setDefault(previous)
        }
    }

    @Test
    fun `singbox backup restores explicit upstream and old archive disables it`() = runTest {
        val provider = object : SingboxBackupProvider {
            override suspend fun export() = BackupSingbox("""{"groups":[],"chain":[]}""")
            override suspend fun restore(data: BackupSingbox) = Unit
        }
        val manager = AppBackupManager(
            fixture.ozeroDs,
            fixture.warpStore,
            fixture.urnStore,
            fixture.splitDao,
            singboxProvider = provider,
        )
        fixture.ozeroDs.edit { it[SettingsKeys.SINGBOX_USE_BYEDPI_UPSTREAM] = true }
        val exported = manager.export(setOf(BackupCategory.SINGBOX))
        assertTrue(JSONObject(requireNotNull(exported.singbox).json).getBoolean("byeDpiUpstream"))
        fixture.ozeroDs.edit { it[SettingsKeys.SINGBOX_USE_BYEDPI_UPSTREAM] = false }
        manager.import(exported, setOf(BackupCategory.SINGBOX))
        assertEquals(true, fixture.ozeroDs.data.first()[SettingsKeys.SINGBOX_USE_BYEDPI_UPSTREAM])
        val old = exported.copy(singbox = BackupSingbox("""{"groups":[],"chain":[]}"""))
        manager.import(old, setOf(BackupCategory.SINGBOX))
        assertEquals(false, fixture.ozeroDs.data.first()[SettingsKeys.SINGBOX_USE_BYEDPI_UPSTREAM])
    }

    @Test
    fun `failed singbox preparation does not change upstream settings or start a commit`() = runTest {
        val provider = object : SingboxBackupProvider {
            override suspend fun export(): BackupSingbox? = null
            override suspend fun restore(data: BackupSingbox): Unit = error("Unprepared restore")
            override suspend fun prepareRestore(data: BackupSingbox): suspend () -> Unit {
                assertEquals(false, fixture.ozeroDs.data.first()[SettingsKeys.SINGBOX_USE_BYEDPI_UPSTREAM])
                throw IllegalArgumentException("broken fixture")
            }
        }
        val manager = AppBackupManager(
            fixture.ozeroDs, fixture.warpStore, fixture.urnStore, fixture.splitDao, singboxProvider = provider,
        )
        fixture.ozeroDs.edit { it[SettingsKeys.SINGBOX_USE_BYEDPI_UPSTREAM] = false }
        val archive = manager.export(emptySet()).copy(
            singbox = BackupSingbox("""{"groups":[],"chain":[42],"byeDpiUpstream":true}"""),
        )

        val failure = runCatching { manager.import(archive, setOf(BackupCategory.SINGBOX)) }.exceptionOrNull()
        assertTrue(failure is IllegalArgumentException)
        assertEquals(false, fixture.ozeroDs.data.first()[SettingsKeys.SINGBOX_USE_BYEDPI_UPSTREAM])
    }

    @Test
    fun `prepared singbox commit sees enabled upstream after validation`() = runTest {
        val upstream = SettingsKeys.SINGBOX_USE_BYEDPI_UPSTREAM
        val observed = mutableListOf<Boolean?>()
        val provider = object : SingboxBackupProvider {
            override suspend fun export(): BackupSingbox? = null
            override suspend fun restore(data: BackupSingbox): Unit = error("Unprepared restore")
            override suspend fun prepareRestore(data: BackupSingbox): suspend () -> Unit {
                observed += fixture.ozeroDs.data.first()[upstream]
                return { observed += fixture.ozeroDs.data.first()[upstream] }
            }
        }
        val manager = AppBackupManager(
            fixture.ozeroDs, fixture.warpStore, fixture.urnStore, fixture.splitDao, singboxProvider = provider,
        )
        fixture.ozeroDs.edit { it[upstream] = false }
        val archive = manager.export(emptySet()).copy(
            singbox = BackupSingbox("""{"groups":[],"chain":[],"byeDpiUpstream":true}"""),
        )

        manager.import(archive, setOf(BackupCategory.SINGBOX))

        assertEquals(listOf<Boolean?>(false, true), observed)
        assertEquals(true, fixture.ozeroDs.data.first()[upstream])
    }

    @Test
    fun `failed singbox restore keeps existing upstream enabled`() = runTest {
        val provider = object : SingboxBackupProvider {
            override suspend fun export() = BackupSingbox("""{"groups":[],"chain":[]}""")
            override suspend fun restore(data: BackupSingbox) {
                throw java.io.IOException("fixture")
            }
        }
        val manager = AppBackupManager(
            fixture.ozeroDs,
            fixture.warpStore,
            fixture.urnStore,
            fixture.splitDao,
            singboxProvider = provider,
        )
        val archive = manager.export(setOf(BackupCategory.SINGBOX))
        fixture.ozeroDs.edit { it[SettingsKeys.SINGBOX_USE_BYEDPI_UPSTREAM] = true }
        assertTrue(runCatching { manager.import(archive, setOf(BackupCategory.SINGBOX)) }.isFailure)
        assertEquals(true, fixture.ozeroDs.data.first()[SettingsKeys.SINGBOX_USE_BYEDPI_UPSTREAM])
    }

    @Test
    fun `full encrypted archive restores sing-box only when selected and legacy backups remain unchanged`() = runTest {
        val snapshot = BackupSingbox("""{"groups":[],"chain":[],"selected":-1}""")
        val restored = mutableListOf<BackupSingbox>()
        val provider = object : SingboxBackupProvider {
            override suspend fun export(): BackupSingbox = snapshot
            override suspend fun restore(data: BackupSingbox) {
                restored += data
            }
        }
        val withSingbox = AppBackupManager(
            fixture.ozeroDs,
            fixture.warpStore,
            fixture.urnStore,
            fixture.splitDao,
            singboxProvider = provider,
        )
        val full = AppBackupSerializer.deserializeAuto(AppBackupSerializer.serializeEncrypted(withSingbox.export()))
        assertTrue(BackupCategory.SINGBOX in BackupCategory.availableIn(full))
        assertNull(withSingbox.export(setOf(BackupCategory.SPLIT_TUNNEL)).singbox)
        withSingbox.import(full, setOf(BackupCategory.GENERAL_SETTINGS))
        assertTrue(restored.isEmpty())
        withSingbox.import(full)
        val parsed = JSONObject(restored.single().json)
        assertEquals(-1, parsed.getInt("selected"))
        assertEquals(0, parsed.getJSONArray("groups").length())
        assertEquals(0, parsed.getJSONArray("chain").length())
        val old = AppBackupSerializer.deserialize("""{"version":4,"exportedAt":"fixture"}""")
        withSingbox.import(old)
        assertEquals(1, restored.size)
    }

    @Test
    fun `unused MASQUE leaves existing backup format unchanged`() = runTest {
        val store = mockk<MasqueProfileStore>(relaxed = true)
        every { store.settings() } returns flowOf(MasqueSettings())
        val integrated = AppBackupManager(
            fixture.ozeroDs, fixture.warpStore, fixture.urnStore, fixture.splitDao, fixture.fptnStore,
            urnetworkDeviceIdentity = fixture.urnIdentity,
            masqueStore = store,
        )
        val old = fixture.manager.export()
        val new = integrated.export()
        assertNull(new.masque)
        assertEquals(old.copy(exportedAt = new.exportedAt), new)
        assertFalse(AppBackupSerializer.serialize(new).contains("\"masque\""))
    }

    @Test
    fun `MASQUE backup never touches other categories and old backups never restore MASQUE`() = runTest {
        val store = mockk<MasqueProfileStore>(relaxed = true)
        every { store.settings() } returns flowOf(MasqueSettings(corrupt = true))
        val integrated = AppBackupManager(
            fixture.ozeroDs,
            fixture.warpStore,
            fixture.urnStore,
            fixture.splitDao,
            fixture.fptnStore,
            masqueStore = store,
        )
        fixture.ozeroDs.edit { it[SettingsKeys.IPV6_ENABLED] = true }
        assertEquals(true, integrated.export(setOf(BackupCategory.GENERAL_SETTINGS)).settings.ipv6Enabled)
        assertFailsWith<IllegalStateException> { integrated.export() }
        val legacy = fixture.makeMinimalBackup()
        integrated.import(legacy)
        coVerify(exactly = 0) { store.restore(any(), any(), any()) }
        val invalid = legacy.copy(masque = BackupMasque("invalid", "H2", false))
        integrated.import(invalid, setOf(BackupCategory.GENERAL_SETTINGS))
        assertFailsWith<IllegalArgumentException> { integrated.import(invalid) }
        assertEquals(true, fixture.ozeroDs.data.first()[SettingsKeys.IPV6_ENABLED])
    }

    @Test
    fun `MASQUE category exports registered profile or changed settings and imports independently`() = runTest {
        val store = mockk<MasqueProfileStore>(relaxed = true)
        val json = """{"private_key":"test","endpoint_pub_key":"test","endpoint_v4":"192.0.2.1",
            |"ipv4":"192.0.2.2","ipv6":"2001:db8::1","id":"test","access_token":"test"}
        """.trimMargin()
        val profile = MasqueProfile.parse(json)
        val integrated = AppBackupManager(
            fixture.ozeroDs,
            fixture.warpStore,
            fixture.urnStore,
            fixture.splitDao,
            fixture.fptnStore,
            masqueStore = store,
        )
        every { store.settings() } returns flowOf(MasqueSettings(profile = profile))
        val categories = setOf(BackupCategory.MASQUE)
        assertEquals(BackupMasque(json, "AUTO", true), integrated.export(categories).masque)
        every { store.settings() } returns flowOf(MasqueSettings(transport = MasqueTransport.H2))
        assertEquals(BackupMasque(null, "H2", true), integrated.export(categories).masque)
        every { store.settings() } returns flowOf(MasqueSettings(autoEnabled = false))
        assertEquals(BackupMasque(null, "AUTO", false), integrated.export(categories).masque)
        val data = fixture.makeMinimalBackup().copy(masque = BackupMasque(json, "H2", false))
        integrated.import(data, categories)
        coVerify(exactly = 1) {
            store.restore(match<MasqueProfile> { it.exportJson() == json }, MasqueTransport.H2, false)
        }
        assertNull(fixture.ozeroDs.data.first()[SettingsKeys.MANUAL_ENGINE])
    }

    @Test
    fun `export then import — полный roundtrip с категориями ALL`() = runTest {
        fixture.ozeroDs.edit { prefs ->
            prefs[SettingsKeys.SPLIT_MODE] = "per_app"
            prefs[SettingsKeys.IPV6_ENABLED] = true
            prefs[SettingsKeys.ENGINE_AUTO_PRIORITY] = "warp"
            prefs[SettingsKeys.TRAFFIC_MODE] = "PROXY"
        }
        fixture.warpStore.slots.value = listOf(fixture.sampleWarpSlot)
        fixture.urnStore.inject {
            it.copy(byJwt = "jwt", selectedLocation = UrnetworkLocationSelection("RU", null, null))
        }
        fixture.splitDao.rules.value = listOf(AppSplitRule("com.example", true))

        val exported = fixture.manager.export()
        val jsonString = AppBackupSerializer.serialize(exported)

        val freshDs = FakePreferencesDataStore()
        val freshWarp = FakeWarpSlotStore()
        val freshUrn = FakeUrnetworkStore()
        val freshDao = FakeSplitRuleDao()
        val freshFptn = FakeFptnStore()
        val freshManager = AppBackupManager(freshDs, freshWarp, freshUrn, freshDao, freshFptn)

        freshManager.import(AppBackupSerializer.deserialize(jsonString))

        assertEquals("per_app", freshDs.data.first()[SettingsKeys.SPLIT_MODE])
        assertEquals(true, freshDs.data.first()[SettingsKeys.IPV6_ENABLED])
        assertEquals("warp", freshDs.data.first()[SettingsKeys.ENGINE_AUTO_PRIORITY])
        assertEquals("PROXY", freshDs.data.first()[SettingsKeys.TRAFFIC_MODE])
        assertEquals(1, freshWarp.slots.value.size)
        assertEquals("jwt", freshUrn.config().first().byJwt)
        assertEquals("RU", freshUrn.config().first().selectedLocation.countryCode)
        assertEquals(1, freshDao.rules.value.size)
    }

    @Test
    fun `export with provider — strategy block в backup`() = runTest {
        val provider = FakeStrategyBackupProvider()
        provider.exported = BackupStrategy(
            settings = BackupStrategySettings(requestsPerDomain = 3, evolutionTargetFitness = 0.95f),
        )
        val mgr = AppBackupManager(
            fixture.ozeroDs,
            fixture.warpStore,
            fixture.urnStore,
            fixture.splitDao,
            fptnStore = fixture.fptnStore,
            strategyProvider = provider,
        )
        val data = mgr.export()
        assertEquals(provider.exported, data.strategy)
    }

    @Test
    fun `import strategy — provider получает данные`() = runTest {
        val provider = FakeStrategyBackupProvider()
        val mgr = AppBackupManager(
            fixture.ozeroDs,
            fixture.warpStore,
            fixture.urnStore,
            fixture.splitDao,
            fptnStore = fixture.fptnStore,
            strategyProvider = provider,
        )
        val strategy = BackupStrategy(settings = BackupStrategySettings(evolutionTargetFitness = 0.88f))
        mgr.import(fixture.makeMinimalBackup().copy(strategy = strategy))
        assertEquals(strategy, provider.imported)
    }

    @Test
    fun `import strategy null — provider не вызывается`() = runTest {
        val provider = FakeStrategyBackupProvider()
        val mgr = AppBackupManager(
            fixture.ozeroDs,
            fixture.warpStore,
            fixture.urnStore,
            fixture.splitDao,
            fptnStore = fixture.fptnStore,
            strategyProvider = provider,
        )
        mgr.import(fixture.makeMinimalBackup())
        assertNull(provider.imported)
    }

    @Test
    fun `v1 backup import — strategy null в v1 формате`() = runTest {
        val v1Json = """{"version":1,"exportedAt":"2025-01-01T00:00:00Z",""" +
            """"settings":{},"urnetwork":{},"warpSlots":[],"splitRules":[]}"""
        val data = AppBackupSerializer.deserialize(v1Json)
        assertEquals(1, data.version)
        assertNull(data.strategy)
    }

    @Test
    fun `BackupCategory ALL покрывает все enum значения — sentinel против забытой категории`() {
        assertEquals(
            BackupCategory.values().toSet(),
            BackupCategory.ALL,
            "BackupCategory.ALL обязан содержать все enum значения — иначе новая категория " +
                "не попадёт в default export/import и приведёт к молчаливой потере настроек",
        )
    }

    @Test
    fun `v2 backup — walletOverride игнорируется при чтении`() = runTest {
        val v2Json = """{"version":2,"exportedAt":"","settings":{},""" +
            """"urnetwork":{"walletOverride":"0xdead","byJwt":"j"},"warpSlots":[],"splitRules":[]}"""
        val data = AppBackupSerializer.deserialize(v2Json)
        assertEquals("j", data.urnetwork.byJwt)
    }
}
