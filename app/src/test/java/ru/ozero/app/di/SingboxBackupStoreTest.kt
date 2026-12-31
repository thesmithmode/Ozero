package ru.ozero.app.di

import android.app.Application
import androidx.datastore.preferences.core.edit
import io.mockk.mockk
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import ru.ozero.app.ui.settings.engines.singbox.SingboxProbeService
import ru.ozero.corebackup.AppBackupManager
import ru.ozero.corebackup.BackupCategory
import ru.ozero.corebackup.BackupSingbox
import ru.ozero.enginescore.settings.SettingsKeys
import ru.ozero.enginesingbox.SINGBOX_AUTO_GROUP_KEY
import ru.ozero.enginesingbox.SINGBOX_PINNED_PROFILE_KEY
import ru.ozero.enginesingbox.SINGBOX_PIN_IDENTITY_KEY
import ru.ozero.enginesingbox.singboxExcludedCountriesKey
import ru.ozero.singboxfmt.KryoSerializer
import ru.ozero.singboxfmt.ShadowsocksBean
import ru.ozero.singboxfmt.TrojanBean
import ru.ozero.singboxroom.entity.SubscriptionGroup

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class SingboxBackupStoreTest : SingboxBackupStoreTestFixture() {

    @Test
    fun localAndSubscriptionProfilesRestoreWithNewIdsAndTheSameSelectedServerAndChainOrder() = runBlocking {
        val source = database()
        val bundled = bundledSingboxGroups(RuntimeEnvironment.getApplication()).first()
        val local = source.subscriptionGroupDao().insert(SubscriptionGroup(name = "Local", autoUpdate = false))
        val remote = source.subscriptionGroupDao().insert(
            SubscriptionGroup(
                name = "Sub", subscriptionUrl = "https://fixture.invalid/list", userOrder = 2,
                allowInsecureTls = true, updateWhenConnectedOnly = true, isBuiltin = true,
            ),
        )
        source.subscriptionGroupDao().insert(
            SubscriptionGroup(name = "Built in", subscriptionUrl = bundled.url, isBuiltin = true, userOrder = 3),
        )
        val a = source.proxyProfileDao().insert(row(local, "A"))
        val b = source.proxyProfileDao().insert(row(remote, "B"))
        source.proxyChainDao().replace(listOf(b, a))
        val sourcePrefs = Prefs()
        sourcePrefs.edit { it[SingboxProbeService.SELECTED_PROFILE_KEY] = a }
        val archive = requireNotNull(SingboxBackupStore(source, sourcePrefs, context).export())
        assertFalse(archive.toString().contains("synthetic-fixture"))

        val destination = database()
        val old = destination.subscriptionGroupDao().insert(SubscriptionGroup(id = 30, name = "Old"))
        destination.proxyProfileDao().insert(row(old, "Old").copy(id = 50))
        val restoredPrefs = Prefs()
        SingboxBackupStore(destination, restoredPrefs, context).restore(archive)

        val groups = destination.subscriptionGroupDao().getAll()
        assertEquals(listOf("Local", "Sub", "Built in"), groups.map { it.name })
        assertTrue(groups.last().isBuiltin)
        assertFalse(groups[1].isBuiltin)
        assertFalse(groups.first().autoUpdate)
        assertEquals("https://fixture.invalid/list", groups[1].subscriptionUrl)
        assertTrue(groups[1].updateWhenConnectedOnly)
        assertFalse(groups[1].allowInsecureTls)
        val newA = destination.proxyProfileDao().getByGroupId(groups.first().id).single()
        val newB = destination.proxyProfileDao().getByGroupId(groups[1].id).single()
        assertNotEquals(a, newA.id)
        assertNotEquals(b, newB.id)
        assertEquals(-1, newA.latencyMs)
        assertEquals(newA.id, restoredPrefs.data.first()[SingboxProbeService.SELECTED_PROFILE_KEY])
        val active = requireNotNull(restoredPrefs.data.first()[SingboxProbeService.BEAN_KEY])
        assertEquals("synthetic-fixture", KryoSerializer.deserialize<TrojanBean>(active).password)
        assertEquals("A", KryoSerializer.deserialize<TrojanBean>(active).name)
        assertEquals(listOf(newB.id, newA.id), destination.proxyChainDao().getAll().map { it.profileId })
    }

    @Test
    fun invalidSingboxBackupDoesNotEnableItsRequestedUpstream() = runBlocking {
        val destination = database()
        val groups = destination.subscriptionGroupDao()
        val original = groups.insert(SubscriptionGroup(name = "Keep"))
        val generalPrefs = Prefs()
        generalPrefs.edit { it[SettingsKeys.SINGBOX_USE_BYEDPI_UPSTREAM] = false }
        val manager = AppBackupManager(
            generalPrefs,
            warpSlotStore = mockk(),
            urnetworkStore = mockk(),
            splitRuleDao = mockk(),
            singboxProvider = SingboxBackupStore(destination, Prefs(), context),
        )
        val archive = manager.export(emptySet()).copy(
            singbox = BackupSingbox("""{"groups":[],"chain":[42],"byeDpiUpstream":true}"""),
        )

        val failure = runCatching { manager.import(archive, setOf(BackupCategory.SINGBOX)) }.exceptionOrNull()
        assertTrue(failure is IllegalArgumentException)
        assertEquals(false, generalPrefs.data.first()[SettingsKeys.SINGBOX_USE_BYEDPI_UPSTREAM])
        assertEquals(listOf(original), groups.getAll().map { it.id })
    }

    @Test
    fun pinnedServerReturnsOnlyWithinItsGroupWithItsOriginalCredentials() = runBlocking {
        val db = database()
        val groups = db.subscriptionGroupDao()
        val profiles = db.proxyProfileDao()
        val group = groups.insert(SubscriptionGroup(name = "First"))
        val other = groups.insert(SubscriptionGroup(name = "Second"))
        val original = row(group, "Berlin")
        val id = profiles.insert(original)
        val prefs = Prefs()
        prefs.edit {
            it[SingboxProbeService.SELECTED_PROFILE_KEY] = id
            it[SINGBOX_PINNED_PROFILE_KEY] = id
            it[SingboxProbeService.BEAN_KEY] = original.beanBlob
        }
        reconcileSubscriptionSelection(prefs, profiles)
        val replacement = KryoSerializer.deserialize<TrojanBean>(original.beanBlob).apply {
            password = "different-password"
        }
        profiles.replaceForGroup(group, listOf(original.copy(beanBlob = KryoSerializer.serialize(replacement))))
        profiles.insert(row(other, "Berlin"))
        reconcileSubscriptionSelection(prefs, profiles)
        val missing = prefs.data.first()
        assertEquals(id, missing[SingboxProbeService.SELECTED_PROFILE_KEY])
        assertEquals(id, missing[SINGBOX_PINNED_PROFILE_KEY])
        assertNull(missing[SingboxProbeService.BEAN_KEY])

        val returned = row(group, "Renamed")
        profiles.replaceForGroup(group, listOf(returned))
        val newId = profiles.getByGroupId(group).single().id
        assertNotEquals(id, newId)
        reconcileSubscriptionSelection(prefs, profiles)
        val restored = prefs.data.first()
        assertEquals(newId, restored[SingboxProbeService.SELECTED_PROFILE_KEY])
        assertEquals(newId, restored[SINGBOX_PINNED_PROFILE_KEY])
        assertTrue(returned.beanBlob.contentEquals(restored[SingboxProbeService.BEAN_KEY]))
    }

    @Test
    fun missingPinExportsWithoutCredentialsAndRestoresWithoutSelectingAnotherRow() = runBlocking {
        val db = database()
        val group = db.subscriptionGroupDao().insert(SubscriptionGroup(name = "Group"))
        val profiles = db.proxyProfileDao()
        val id = profiles.insert(row(group, "Removed"))
        val prefs = Prefs()
        prefs.edit {
            it[SingboxProbeService.SELECTED_PROFILE_KEY] = id
            it[SINGBOX_PINNED_PROFILE_KEY] = id
        }
        reconcileSubscriptionSelection(prefs, profiles)
        profiles.deleteByGroupId(group)
        reconcileSubscriptionSelection(prefs, profiles)
        val archive = requireNotNull(SingboxBackupStore(db, prefs, context).export())
        assertFalse(archive.json.contains(requireNotNull(prefs.data.first()[SINGBOX_PIN_IDENTITY_KEY])))
        assertFalse(archive.json.contains("synthetic-fixture"))
        assertFalse(archive.json.contains("fixture.invalid"))
        val destination = database()
        val restored = Prefs()
        val store = SingboxBackupStore(destination, restored, context)
        val conflict = BackupSingbox(JSONObject(archive.json).put("selected", -1L).toString())
        assertTrue(runCatching { store.restore(conflict) }.exceptionOrNull() is IllegalArgumentException)
        store.restore(archive)
        val values = restored.data.first()
        val pinned = requireNotNull(values[SINGBOX_PINNED_PROFILE_KEY])
        assertEquals(pinned, values[SingboxProbeService.SELECTED_PROFILE_KEY])
        assertNotEquals(-1L, pinned)
        assertNull(values[SingboxProbeService.BEAN_KEY])
        val newGroup = destination.subscriptionGroupDao().getAll().single().id
        val replacement = destination.proxyProfileDao().insert(row(newGroup, "Replacement"))
        assertNotEquals(replacement, pinned)
    }

    @Test
    fun automaticPolicyRoundTripsWithRemappedIdsAndLegacyArchiveClearsPolicy() = runBlocking {
        val source = database()
        val a = source.subscriptionGroupDao().insert(SubscriptionGroup(name = "A"))
        val b = source.subscriptionGroupDao().insert(SubscriptionGroup(name = "B"))
        val profile = source.proxyProfileDao().insert(row(b, "Pinned"))
        val sourcePrefs = Prefs()
        sourcePrefs.edit {
            it[SingboxProbeService.SELECTED_PROFILE_KEY] = profile
            it[SINGBOX_AUTO_GROUP_KEY] = b
            it[SINGBOX_PINNED_PROFILE_KEY] = profile
            it[singboxExcludedCountriesKey(a)] = setOf("DE")
            it[singboxExcludedCountriesKey(b)] = setOf("JP")
        }
        reconcileSubscriptionSelection(sourcePrefs, source.proxyProfileDao())
        val archive = requireNotNull(SingboxBackupStore(source, sourcePrefs, context).export())
        val destination = database()
        val old = destination.subscriptionGroupDao().insert(SubscriptionGroup(id = 100, name = "Old"))
        destination.proxyProfileDao().insert(row(old, "Old").copy(id = 100))
        val prefs = Prefs()
        prefs.edit { it[singboxExcludedCountriesKey(old)] = setOf("FR") }
        val store = SingboxBackupStore(destination, prefs, context)
        store.restore(archive)
        val groups = destination.subscriptionGroupDao().getAll()
        val newA = groups.single { it.name == "A" }.id
        val newB = groups.single { it.name == "B" }.id
        val newProfile = destination.proxyProfileDao().getByGroupId(newB).single().id
        val restored = prefs.data.first()
        assertEquals(newB, restored[SINGBOX_AUTO_GROUP_KEY])
        assertEquals(newProfile, restored[SINGBOX_PINNED_PROFILE_KEY])
        assertEquals(newProfile, restored[SingboxProbeService.SELECTED_PROFILE_KEY])
        assertEquals(setOf("DE"), restored[singboxExcludedCountriesKey(newA)])
        assertEquals(setOf("JP"), restored[singboxExcludedCountriesKey(newB)])
        assertNull(restored[singboxExcludedCountriesKey(old)])

        val legacy = JSONObject(archive.json).apply {
            remove("autoGroup")
            remove("pinnedProfile")
            remove("autoExcludedCountries")
        }
        store.restore(BackupSingbox(legacy.toString()))
        val cleared = prefs.data.first()
        assertNull(cleared[SINGBOX_AUTO_GROUP_KEY])
        assertNull(cleared[SINGBOX_PINNED_PROFILE_KEY])
        assertTrue(cleared.asMap().keys.none { it.name.startsWith("singbox_auto_excluded_countries_") })
    }

    @Test
    fun standaloneProfileKeepsCredentialsAndExplicitAutoDoesNotBringThemBack() = runBlocking {
        val oldPrefs = Prefs()
        val original = database()
        val source = SingboxBackupStore(original, oldPrefs, context)
        assertNull(source.export())
        val standalone = row(1L, "Old local config").beanBlob
        oldPrefs.edit { it[SingboxProbeService.BEAN_KEY] = standalone }
        val archived = requireNotNull(source.export())

        val newPrefs = Prefs()
        val dest = database()
        newPrefs.edit { it[SingboxProbeService.SELECTED_PROFILE_KEY] = -1L }
        val restored = SingboxBackupStore(dest, newPrefs, context)
        restored.restore(archived)
        val values = newPrefs.data.first()
        assertNull(values[SingboxProbeService.SELECTED_PROFILE_KEY])
        val imported = KryoSerializer.deserialize<TrojanBean>(requireNotNull(values[SingboxProbeService.BEAN_KEY]))
        assertEquals("Old local config", imported.name)
        assertEquals("synthetic-fixture", imported.password)

        oldPrefs.edit { it[SingboxProbeService.SELECTED_PROFILE_KEY] = -1L }
        val auto = requireNotNull(source.export())
        assertFalse(JSONObject(auto.json).has("standalone"))
        restored.restore(auto)
        assertEquals(-1L, newPrefs.data.first()[SingboxProbeService.SELECTED_PROFILE_KEY])
        assertNull(newPrefs.data.first()[SingboxProbeService.BEAN_KEY])
    }

    @Test
    fun backupRefusesToSilentlyChangeAStoredProtocolOrDropAnUnknownSelection() = runBlocking {
        val db = database()
        val prefs = Prefs()
        val store = SingboxBackupStore(db, prefs, context)
        prefs.edit { it[SingboxProbeService.SELECTED_PROFILE_KEY] = 999L }
        assertTrue(runCatching { store.export() }.exceptionOrNull() is IllegalArgumentException)
        prefs.edit { it.remove(SingboxProbeService.SELECTED_PROFILE_KEY) }
        val group = db.subscriptionGroupDao().insert(SubscriptionGroup(name = "Keep"))
        db.proxyProfileDao().insert(row(group, "Still stored").copy(protocolType = 0))
        assertTrue(runCatching { store.export() }.exceptionOrNull() is IllegalArgumentException)
        assertEquals("Still stored", db.proxyProfileDao().getByGroupId(group).single().name)
    }

    @Test
    fun backupDoesNotSilentlyDropMissingAutomaticGroupOnEmptyCatalog() = runBlocking {
        val prefs = Prefs()
        prefs.edit { it[SINGBOX_AUTO_GROUP_KEY] = 999L }
        val store = SingboxBackupStore(database(), prefs, context)
        assertTrue(runCatching { store.export() }.exceptionOrNull() is IllegalArgumentException)
    }

    @Test
    fun longLivedProfileIdsRemapOnACleanInstallWithoutRefreshingLocalGroups() = runBlocking {
        val source = database()
        val group = source.subscriptionGroupDao().insert(SubscriptionGroup(name = "Imported file", autoUpdate = true))
        val largeId = Int.MAX_VALUE.toLong() + 19
        val original = ShadowsocksBean().apply {
            name = "Local selection"
            serverAddress = "saved.invalid"
            serverPort = 8443
        }
        source.proxyProfileDao().insert(
            row(group, "Stored").copy(id = largeId, protocolType = 3, beanBlob = KryoSerializer.serialize(original)),
        )
        source.proxyChainDao().replace(listOf(largeId))
        val prefs = Prefs()
        prefs.edit { it[SingboxProbeService.SELECTED_PROFILE_KEY] = largeId }
        val backup = requireNotNull(SingboxBackupStore(source, prefs, context).export())
        val target = database()
        val targetPrefs = Prefs()
        SingboxBackupStore(target, targetPrefs, context).restore(backup)
        val imported = target.subscriptionGroupDao().getAll().single()
        assertFalse(imported.autoUpdate)
        val selected = target.proxyProfileDao().getByGroupId(imported.id).single()
        assertNotEquals(largeId, selected.id)
        assertEquals(selected.id, targetPrefs.data.first()[SingboxProbeService.SELECTED_PROFILE_KEY])
        assertEquals(listOf(selected.id), target.proxyChainDao().getAll().map { it.profileId })
        val recovered = KryoSerializer.deserialize<ShadowsocksBean>(selected.beanBlob)
        assertEquals("saved.invalid", recovered.serverAddress)
        assertEquals(8443, recovered.serverPort)
    }

    @Test
    fun exportRejectsProfilesWhoseCombinedPortableSizeExceedsTheLimit() = runBlocking {
        val db = database()
        val group = db.subscriptionGroupDao().insert(SubscriptionGroup(name = "Large"))
        val template = row(group, "Large")
        val bean = KryoSerializer.deserialize<TrojanBean>(template.beanBlob)
        bean.password = "x".repeat(256 * 1024)
        val blob = KryoSerializer.serialize(bean)
        repeat(41) { index ->
            db.proxyProfileDao().insert(template.copy(name = "Profile $index", beanBlob = blob))
        }
        val failure = runCatching { SingboxBackupStore(db, Prefs(), context).export() }.exceptionOrNull()
        assertTrue(failure is IllegalArgumentException)
        assertEquals("Sing-box backup is too large", failure?.message)
        assertEquals(41, db.proxyProfileDao().getByGroupId(group).size)
    }
}
