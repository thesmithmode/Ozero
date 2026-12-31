package ru.ozero.app.di

import android.app.Application
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.room.Room
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import ru.ozero.app.ui.settings.engines.singbox.SingboxProbeService
import ru.ozero.enginesingbox.SINGBOX_AUTO_GROUP_KEY
import ru.ozero.enginesingbox.SINGBOX_PINNED_PROFILE_KEY
import ru.ozero.enginesingbox.singboxExcludedCountriesKey
import ru.ozero.singboxfmt.BuiltinSubscriptionIdentity
import ru.ozero.singboxroom.SingboxDatabase
import ru.ozero.singboxroom.entity.ProxyProfile
import ru.ozero.singboxroom.entity.SubscriptionGroup
import ru.ozero.singboxsubscription.GroupSeeder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class AndroidCatalogUpgradeTest {
    @Test fun `startup keeps retained builtin profiles and selection after storage reopens`() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val dbName = "catalog-upgrade-test.db"
        val prefsFile = context.cacheDir.resolve("catalog-upgrade-test.preferences_pb")
        context.deleteDatabase(dbName)
        prefsFile.delete()
        var db = Room.databaseBuilder(context, SingboxDatabase::class.java, dbName).build()
        var job = SupervisorJob()
        var prefs = PreferenceDataStoreFactory.create(scope = CoroutineScope(job + Dispatchers.IO)) { prefsFile }
        val presets = bundledSingboxGroups(context)
        try {
            val retired = seedPreviousCatalog(db, prefs, presets)
            val groups = db.subscriptionGroupDao()
            val profiles = db.proxyProfileDao()
            val refreshed = requireNotNull(groups.getByUrl(presets.first().url))
            groups.update(
                refreshed.copy(autoUpdate = false, lastUpdated = 123, lastAttemptAt = 124, lastServerCount = 1),
            )
            profiles.insert(
                ProxyProfile(groupId = refreshed.id, name = "Refreshed", beanBlob = byteArrayOf(3), protocolType = 1),
            )
            val retained = requireNotNull(groups.getByUrl(retired.url))
            val retainedId = retained.id
            groups.update(retained.copy(lastUpdated = 125, lastServerCount = 1))
            val bean = byteArrayOf(4)
            val profileId = profiles.insert(
                ProxyProfile(groupId = retainedId, name = "Retained", beanBlob = bean, protocolType = 1),
            )
            val id = groups.insert(SubscriptionGroup(name = presets.last().name, isBuiltin = false, autoUpdate = false))
            profiles.insert(
                ProxyProfile(groupId = id, name = "Local", beanBlob = byteArrayOf(1, 2), protocolType = 1),
            )
            prefs.edit {
                it[SINGBOX_AUTO_GROUP_KEY] = retainedId
                it[SINGBOX_PINNED_PROFILE_KEY] = profileId
                it[SingboxProbeService.SELECTED_PROFILE_KEY] = profileId
                it[SingboxProbeService.BEAN_KEY] = bean
                it[singboxExcludedCountriesKey(retainedId)] = setOf("DE")
            }
            val expectedGroups = groups.getAll()
            val expectedProfiles = profiles.getByGroupId(id)
            val refreshedProfiles = profiles.getByGroupId(refreshed.id)
            val retainedProfiles = profiles.getByGroupId(retainedId)
            assertEquals(125L, groups.getById(retainedId)?.lastUpdated)
            assertEquals(1, retainedProfiles.size)
            assertSelection(prefs.data.first(), retainedId, profileId, bean)
            db.close()
            job.cancelAndJoin()
            db = Room.databaseBuilder(context, SingboxDatabase::class.java, dbName).build()
            job = SupervisorJob()
            prefs = PreferenceDataStoreFactory.create(scope = CoroutineScope(job + Dispatchers.IO)) { prefsFile }
            assertEquals(expectedGroups, db.subscriptionGroupDao().getAll())
            assertEquals(expectedProfiles, db.proxyProfileDao().getByGroupId(id))
            assertEquals(refreshedProfiles, db.proxyProfileDao().getByGroupId(refreshed.id))
            assertEquals(retainedProfiles, db.proxyProfileDao().getByGroupId(retainedId))
            assertSelection(prefs.data.first(), retainedId, profileId, bean)

            SingboxModule.provideGroupSeeder(db.subscriptionGroupDao(), prefs, context)
                .seedPresetsAutomatically(bundledSingboxGroups(context))

            val upgraded = db.subscriptionGroupDao()
            val added = requireNotNull(upgraded.getByUrl(presets.last().url))
            assertTrue(added.isBuiltin)
            assertEquals(presets.last().name, added.name)
            assertEquals(expectedGroups, upgraded.getAll().filterNot { it.id == added.id })
            assertEquals(expectedProfiles, db.proxyProfileDao().getByGroupId(id))
            assertEquals(refreshedProfiles, db.proxyProfileDao().getByGroupId(refreshed.id))
            assertEquals(retainedProfiles, db.proxyProfileDao().getByGroupId(retainedId))
            assertSelection(prefs.data.first(), retainedId, profileId, bean)
        } finally {
            db.close()
            job.cancelAndJoin()
            context.deleteDatabase(dbName)
            prefsFile.delete()
        }
    }

    private suspend fun seedPreviousCatalog(
        db: SingboxDatabase,
        prefs: DataStore<Preferences>,
        presets: List<GroupSeeder.PresetGroup>,
    ): GroupSeeder.PresetGroup {
        val retired = GroupSeeder.PresetGroup("Retired", "https://retired.example", "singbox", "retired")
        assertFalse(presets.any { it.url == retired.url })
        val previous = presets.dropLast(1) + retired
        val history = SingboxPresetSeedHistory(prefs, {
            previous.map { BuiltinSubscriptionIdentity.Preset(it.provider, it.id, it.url, it.previousUrls) }
        }) { previous.map { it.url } }
        val groups = db.subscriptionGroupDao()
        GroupSeeder(groups, history).seedPresetsAutomatically(previous)
        assertTrue("builtin:singbox:retired" in history.keys())
        assertFalse(groups.getAll().any { it.subscriptionUrl == presets.last().url })
        return retired
    }

    private fun assertSelection(prefs: Preferences, groupId: Long, profileId: Long, bean: ByteArray) {
        assertEquals(groupId, prefs[SINGBOX_AUTO_GROUP_KEY])
        assertEquals(profileId, prefs[SINGBOX_PINNED_PROFILE_KEY])
        assertEquals(profileId, prefs[SingboxProbeService.SELECTED_PROFILE_KEY])
        assertArrayEquals(bean, prefs[SingboxProbeService.BEAN_KEY])
        assertEquals(setOf("DE"), prefs[singboxExcludedCountriesKey(groupId)])
    }
}
