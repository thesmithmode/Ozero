package ru.ozero.app.di

import android.app.Application
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.room.Room
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import ru.ozero.app.ui.settings.engines.singbox.SingboxProbeService
import ru.ozero.enginesingbox.SINGBOX_AUTO_GROUP_KEY
import ru.ozero.enginesingbox.SINGBOX_PINNED_PROFILE_KEY
import ru.ozero.singboxroom.SingboxDatabase
import ru.ozero.singboxroom.entity.ProxyProfile
import ru.ozero.singboxroom.entity.SubscriptionGroup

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
            SingboxModule.provideGroupSeeder(db.subscriptionGroupDao(), prefs, context)
                .seedPresetsAutomatically(presets)
            val groups = db.subscriptionGroupDao()
            val profiles = db.proxyProfileDao()
            val refreshed = requireNotNull(groups.getByUrl(presets.first().url))
            groups.update(refreshed.copy(lastUpdated = 123, lastAttemptAt = 124, lastServerCount = 1))
            profiles.insert(
                ProxyProfile(groupId = refreshed.id, name = "Refreshed", beanBlob = byteArrayOf(3), protocolType = 1),
            )
            val retainedUrl = "https://retired.example"
            assertFalse(presets.any { it.url == retainedUrl })
            val retainedId = groups.insert(
                SubscriptionGroup(
                    name = "Retired", subscriptionUrl = retainedUrl, isBuiltin = true,
                    lastUpdated = 125, lastServerCount = 1,
                ),
            )
            val profileId = profiles.insert(
                ProxyProfile(groupId = retainedId, name = "Retained", beanBlob = byteArrayOf(4), protocolType = 1),
            )
            val id = groups.insert(SubscriptionGroup(name = "Local", isBuiltin = false, autoUpdate = false))
            profiles.insert(
                ProxyProfile(groupId = id, name = "Local", beanBlob = byteArrayOf(1, 2), protocolType = 1),
            )
            prefs.edit {
                it[SINGBOX_AUTO_GROUP_KEY] = retainedId
                it[SINGBOX_PINNED_PROFILE_KEY] = profileId
                it[SingboxProbeService.SELECTED_PROFILE_KEY] = profileId
            }
            val expectedGroups = groups.getAll()
            val expectedProfiles = profiles.getByGroupId(id)
            val refreshedProfiles = profiles.getByGroupId(refreshed.id)
            val retainedProfiles = profiles.getByGroupId(retainedId)
            assertEquals(125L, groups.getById(retainedId)?.lastUpdated)
            assertEquals(1, retainedProfiles.size)
            assertEquals(retainedId, prefs.data.first()[SINGBOX_AUTO_GROUP_KEY])
            assertEquals(profileId, prefs.data.first()[SINGBOX_PINNED_PROFILE_KEY])
            assertEquals(profileId, prefs.data.first()[SingboxProbeService.SELECTED_PROFILE_KEY])
            db.close()
            job.cancelAndJoin()
            db = Room.databaseBuilder(context, SingboxDatabase::class.java, dbName).build()
            job = SupervisorJob()
            prefs = PreferenceDataStoreFactory.create(scope = CoroutineScope(job + Dispatchers.IO)) { prefsFile }
            assertEquals(expectedGroups, db.subscriptionGroupDao().getAll())
            assertEquals(expectedProfiles, db.proxyProfileDao().getByGroupId(id))
            assertEquals(refreshedProfiles, db.proxyProfileDao().getByGroupId(refreshed.id))
            assertEquals(retainedProfiles, db.proxyProfileDao().getByGroupId(retainedId))
            assertEquals(retainedId, prefs.data.first()[SINGBOX_AUTO_GROUP_KEY])
            assertEquals(profileId, prefs.data.first()[SINGBOX_PINNED_PROFILE_KEY])
            assertEquals(profileId, prefs.data.first()[SingboxProbeService.SELECTED_PROFILE_KEY])

            SingboxModule.provideGroupSeeder(db.subscriptionGroupDao(), prefs, context)
                .seedPresetsAutomatically(bundledSingboxGroups(context))

            assertEquals(expectedGroups, db.subscriptionGroupDao().getAll())
            assertEquals(expectedProfiles, db.proxyProfileDao().getByGroupId(id))
            assertEquals(refreshedProfiles, db.proxyProfileDao().getByGroupId(refreshed.id))
            assertEquals(retainedProfiles, db.proxyProfileDao().getByGroupId(retainedId))
            assertEquals(retainedId, prefs.data.first()[SINGBOX_AUTO_GROUP_KEY])
            assertEquals(profileId, prefs.data.first()[SINGBOX_PINNED_PROFILE_KEY])
            assertEquals(profileId, prefs.data.first()[SingboxProbeService.SELECTED_PROFILE_KEY])
        } finally {
            db.close()
            job.cancelAndJoin()
            context.deleteDatabase(dbName)
            prefsFile.delete()
        }
    }
}
