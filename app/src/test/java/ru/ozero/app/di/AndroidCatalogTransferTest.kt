package ru.ozero.app.di

import android.app.Application
import androidx.datastore.preferences.core.edit
import androidx.lifecycle.viewModelScope
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import ru.ozero.app.ui.settings.engines.singbox.SingboxEngineSettingsViewModel
import ru.ozero.app.ui.settings.engines.singbox.SingboxProbeService
import ru.ozero.corebackup.AppBackupManager
import ru.ozero.corebackup.AppBackupSerializer
import ru.ozero.corebackup.BackupCategory
import ru.ozero.corebackup.contract.desktopPackArchive
import ru.ozero.corebackup.contract.desktopPacks
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.settings.CyberportalCatalog
import ru.ozero.enginescore.settings.CyberportalPack
import ru.ozero.enginescore.settings.GfVpnOptions
import ru.ozero.enginescore.settings.SettingsKeys
import ru.ozero.enginesingbox.SINGBOX_PINNED_PROFILE_KEY
import ru.ozero.enginesingbox.SINGBOX_PIN_IDENTITY_KEY
import ru.ozero.enginesingbox.singboxExcludedCountriesKey
import ru.ozero.enginesingbox.singboxPinIdentity
import ru.ozero.singboxroom.entity.ProxyProfile
import ru.ozero.singboxroom.entity.SubscriptionGroup

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class AndroidCatalogTransferTest : SingboxBackupStoreTestFixture() {
    private val categories = setOf(BackupCategory.GENERAL_SETTINGS, BackupCategory.SINGBOX)
    private val options = GfVpnOptions(serverSelection = "reliability", transport = "H2", autoUpdate = false)
    private val packs = listOf("CP-002", "CP-007").map { CyberportalPack(it, it, "${CyberportalCatalog.ORIGIN}/$it") }

    @Before fun setMain() = Dispatchers.setMain(Dispatchers.Default)

    @After fun resetMain() = Dispatchers.resetMain()

    @Test
    fun confirmedDesktopPackagesMergeWithoutReplacingLocalPoliciesOrImportingCredentials() = runBlocking {
        val target = Client()
        val alias = "${CyberportalCatalog.ORIGIN}:443/CP-002"
        val paused = SubscriptionGroup(
            name = "Manual", subscriptionUrl = alias, autoUpdate = false, updateWhenConnectedOnly = true,
        )
        val id = target.groups.insert(paused)
        val local = target.profiles.insert(row(id, "Local"))
        val identity = requireNotNull(target.profiles.getById(local)?.singboxPinIdentity())
        target.singbox.edit {
            it[SingboxProbeService.SELECTED_PROFILE_KEY] = local
            it[SINGBOX_PINNED_PROFILE_KEY] = local
            it[SINGBOX_PIN_IDENTITY_KEY] = identity
            it[singboxExcludedCountriesKey(id)] = setOf("DE")
        }
        val password = "fixture-only-pass".toCharArray()
        val offer = desktopPacks(desktopPackArchive(password), password)
        assertEquals(packs.map { it.id }, offer.map { it.id })
        assertEquals(listOf(paused.copy(id = id)), target.groups.getAll())
        repeat(2) { saveCyberportalPacks(target.db, target.groups, offer) }
        val groups = target.groups.getAll()
        assertEquals(listOf(alias, packs.last().url), groups.map { it.subscriptionUrl })
        assertEquals(paused.copy(id = id), groups.first())
        assertEquals("CP-007", groups.last().name)
        assertTrue(target.profiles.getByGroupId(groups.last().id).isEmpty())
        assertEquals(local, target.profiles.getByGroupId(id).single().id)
        val settings = target.singbox.data.first()
        assertEquals(local, settings[SingboxProbeService.SELECTED_PROFILE_KEY])
        assertEquals(local, settings[SINGBOX_PINNED_PROFILE_KEY])
        assertEquals(identity, settings[SINGBOX_PIN_IDENTITY_KEY])
        assertEquals(setOf("DE"), settings[singboxExcludedCountriesKey(id)])
        val bytes = AppBackupSerializer.serializeEncrypted(target.manager.export(categories))
        val returned = requireNotNull(AppBackupSerializer.deserializeAuto(bytes).singbox)
        assertFalse(returned.json.contains("secret-fixture"))
        val archive = JSONObject(returned.json)
        assertEquals(local, archive.getLong("pinnedProfile"))
        assertEquals("DE", archive.getJSONObject("autoExcludedCountries").getJSONArray(id.toString()).getString(0))
        val saved = archive.getJSONArray("groups")
        assertEquals(2, saved.length())
        assertTrue(saved.getJSONObject(0).getBoolean("whenConnected"))
        assertFalse(saved.getJSONObject(0).getBoolean("autoUpdate"))
        assertEquals(packs.last().url, saved.getJSONObject(1).getString("url"))
        val bad = desktopPackArchive(password, malformed = true)
        val failure = checkNotNull(runCatching { desktopPacks(bad, password) }.exceptionOrNull())
        assertFalse(failure.stackTraceToString().contains("secret-fixture"))
        assertEquals(groups, target.groups.getAll())
    }

    @Test
    fun manualVlessPreservesTransferredPacksAndRemappedSelection() = runBlocking {
        val source = Client()
        saveCyberportalPacks(source.db, source.groups, packs)
        val group = requireNotNull(source.groups.getByUrl(packs.last().url))
        val selected = source.profiles.insert(row(group.id, "Selected"))
        source.singbox.edit { it[SingboxProbeService.SELECTED_PROFILE_KEY] = selected }
        source.general.edit {
            it[SettingsKeys.MANUAL_ENGINE] = EngineId.GFVPN.name
            it[SettingsKeys.GFVPN_OPTIONS] = options.encode()
        }
        val bytes = AppBackupSerializer.serializeEncrypted(source.manager.export(categories))
        val target = Client()
        val old = target.groups.insert(SubscriptionGroup(id = 30, name = "Old"))
        target.profiles.insert(row(old, "Old").copy(id = 50))
        target.restore(bytes, selected)
        val profile = target.restore(bytes, selected)
        val restored = target.groups.getAll()
        target.importVless()
        assertEquals(restored, target.groups.getAll().filter { it.subscriptionUrl.isNotEmpty() })
        assertEquals(profile, target.profiles.getById(profile.id))
        target.assertSelection(profile)
    }

    @Test
    fun manualVlessOnEmptyClientDoesNotEnableCatalogOrSelectSingbox() = runBlocking {
        val target = Client()
        target.general.edit {
            it[SettingsKeys.MANUAL_ENGINE] = EngineId.GFVPN.name
            it[SettingsKeys.GFVPN_OPTIONS] = options.encode()
        }
        target.importVless()
        assertEquals(1, target.groups.getAll().size)
        target.assertSelection(null)
    }

    private inner class Client {
        val db = database()
        val groups = db.subscriptionGroupDao()
        val profiles = db.proxyProfileDao()
        val general = Prefs()
        val singbox = Prefs()
        val manager = AppBackupManager(
            general, mockk(), mockk(), mockk(), singboxProvider = SingboxBackupStore(db, singbox, context),
        )

        suspend fun restore(bytes: ByteArray, sourceId: Long): ProxyProfile {
            manager.import(AppBackupSerializer.deserializeAuto(bytes), categories)
            val restored = groups.getAll()
            assertEquals(packs.map { it.url }, restored.map { it.subscriptionUrl })
            val profile = restored.flatMap { profiles.getByGroupId(it.id) }.single()
            assertEquals(restored.last().id, profile.groupId)
            assertNotEquals(sourceId, profile.id)
            assertEquals("Selected", profile.name)
            assertSelection(profile)
            return profile
        }

        suspend fun assertSelection(profile: ProxyProfile?) {
            val prefs = general.data.first()
            assertEquals(EngineId.GFVPN.name, prefs[SettingsKeys.MANUAL_ENGINE])
            assertEquals(options, GfVpnOptions.decode(prefs[SettingsKeys.GFVPN_OPTIONS]))
            val selection = singbox.data.first()
            assertEquals(profile?.id, selection[SingboxProbeService.SELECTED_PROFILE_KEY])
            val bean = selection[SingboxProbeService.BEAN_KEY]
            if (profile == null) assertNull(bean) else assertArrayEquals(profile.beanBlob, bean)
        }

        suspend fun importVless() {
            val catalog = mockk<AndroidCyberportalCatalog>(relaxed = true)
            val model = SingboxEngineSettingsViewModel(
                context, singbox, groups, profiles, db.proxyChainDao(), mockk(), mockk(), mockk(), catalog,
            )
            try {
                model.onShowAddManualLinksDialog(true)
                model.onManualLinksFieldChanged(
                    input = "vless://12345678-1234-1234-1234-123456789abc@host.example.com:443?type=tcp#East",
                    groupName = "Local",
                )
                requireNotNull(model.onConfirmManualLinks()).join()
                coVerify(exactly = 0) { catalog.importCatalog() }
                val local = groups.getAll().single { it.subscriptionUrl.isEmpty() }
                assertFalse(local.autoUpdate)
                assertEquals("East", profiles.getByGroupId(local.id).single().name)
            } finally {
                model.viewModelScope.cancel()
            }
        }
    }
}
