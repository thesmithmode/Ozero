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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import ru.ozero.app.ui.settings.engines.singbox.SingboxProbeService
import ru.ozero.enginesingbox.SINGBOX_AUTO_GROUP_KEY
import ru.ozero.enginesingbox.SINGBOX_PINNED_PROFILE_KEY
import ru.ozero.enginesingbox.singboxExcludedCountriesKey
import ru.ozero.singboxfmt.BuiltinSubscriptionIdentity
import ru.ozero.singboxroom.SingboxDatabase
import ru.ozero.singboxsubscription.GroupSeeder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class AndroidOfflineCatalogTest : SingboxBackupStoreTestFixture() {
    @Test
    fun `offline install seeds only the supplied sources and never invents profiles`() = runBlocking {
        val db = database()
        val prefs = Prefs()
        seed(db, prefs, """{"version":1,"groups":[]}""")
        assertTrue(db.subscriptionGroupDao().getAll().isEmpty())
        seed(db, prefs, FIRST)
        val group = db.subscriptionGroupDao().getAll().single()
        assertTrue(group.isBuiltin)
        assertEquals("https://old.example/list", group.subscriptionUrl)
        assertEquals(0L, group.lastUpdated)
        assertTrue(db.proxyProfileDao().getAllFlow().first().isEmpty())
    }

    @Test
    fun `new bundle migrates the mirror without replacing the accepted profile or manual settings`() = runBlocking {
        val file = context.cacheDir.resolve("offline-catalog.preferences_pb")
        val name = "offline-catalog.db"
        context.deleteDatabase(name)
        file.delete()
        suspend fun open(block: suspend (SingboxDatabase, DataStore<Preferences>) -> Unit) {
            val job = SupervisorJob()
            val prefs = PreferenceDataStoreFactory.create(scope = CoroutineScope(job + Dispatchers.IO)) { file }
            val db = Room.databaseBuilder(context, SingboxDatabase::class.java, name).build()
            try {
                block(db, prefs)
            } finally {
                db.close()
                job.cancelAndJoin()
            }
        }
        try {
            var groupId = 0L
            var profileId = 0L
            open { db, prefs ->
                seed(db, prefs, FIRST)
                val group = db.subscriptionGroupDao().getAll().single()
                groupId = group.id
                db.subscriptionGroupDao().update(
                    group.copy(autoUpdate = false, autoUpdateDelay = 720, lastUpdated = 900, lastServerCount = 1),
                )
                profileId = db.proxyProfileDao().insert(row(groupId, "Accepted"))
                prefs.edit {
                    it[SINGBOX_AUTO_GROUP_KEY] = groupId
                    it[SINGBOX_PINNED_PROFILE_KEY] = profileId
                    it[SingboxProbeService.SELECTED_PROFILE_KEY] = profileId
                    it[singboxExcludedCountriesKey(groupId)] = setOf("DE")
                }
            }
            repeat(2) {
                open { db, prefs ->
                    seed(db, prefs, SECOND)
                    val groups = db.subscriptionGroupDao().getAll()
                    assertEquals(2, groups.size)
                    val migrated = groups.single { it.id == groupId }
                    assertEquals("https://new.example/list", migrated.subscriptionUrl)
                    assertEquals(1L, migrated.refreshGeneration)
                    assertEquals(900L, migrated.lastUpdated)
                    assertEquals(1, migrated.lastServerCount)
                    assertEquals(false, migrated.autoUpdate)
                    assertEquals(720, migrated.autoUpdateDelay)
                    assertEquals("https://extra.example/list", groups.single { it.id != groupId }.subscriptionUrl)
                    assertEquals(row(groupId, "Accepted").copy(id = profileId), db.proxyProfileDao().getAllFlow().first().single())
                    val stored = prefs.data.first()
                    assertEquals(groupId, stored[SINGBOX_AUTO_GROUP_KEY])
                    assertEquals(profileId, stored[SINGBOX_PINNED_PROFILE_KEY])
                    assertEquals(profileId, stored[SingboxProbeService.SELECTED_PROFILE_KEY])
                    assertEquals(setOf("DE"), stored[singboxExcludedCountriesKey(groupId)])
                }
            }
        } finally {
            context.deleteDatabase(name)
            file.delete()
        }
    }

    private suspend fun seed(db: SingboxDatabase, prefs: DataStore<Preferences>, json: String) {
        val presets = parseBundledSingboxGroups(json)
        val history = SingboxPresetSeedHistory(prefs, {
            presets.map { BuiltinSubscriptionIdentity.Preset(it.provider, it.id, it.url, it.previousUrls) }
        }) { presets.map { it.url } }
        GroupSeeder(db.subscriptionGroupDao(), history).seedPresetsAutomatically(presets)
    }

    private companion object {
        const val FIRST = """{"version":1,"groups":[
            {"provider":"fixture","id":"main","name":"Main","url":"https://old.example/list"}]}"""
        const val SECOND = """{"version":2,"groups":[
            {"provider":"fixture","id":"main","name":"Main","url":"https://new.example/list",
             "previousUrls":["https://old.example/list"]},
            {"provider":"fixture","id":"extra","name":"Extra","url":"https://extra.example/list"}]}"""
    }
}
