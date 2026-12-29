package ru.ozero.app.di

import android.app.Application
import androidx.datastore.preferences.core.edit
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import ru.ozero.app.ui.settings.engines.singbox.SingboxProbeService
import ru.ozero.corebackup.BackupSingbox
import ru.ozero.singboxroom.dao.ProxyProfileDao
import ru.ozero.singboxroom.entity.ProxyProfile
import ru.ozero.singboxroom.entity.SubscriptionGroup
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class SingboxBackupStoreFailureTest : SingboxBackupStoreTestFixture() {
    @Test
    fun partialProfileWriteRollsBackDatabaseAndLeavesSelectionIntact() = runBlocking {
        val source = database()
        val sourceGroup = source.subscriptionGroupDao().insert(SubscriptionGroup(name = "Imported"))
        source.proxyProfileDao().insert(row(sourceGroup, "First"))
        source.proxyProfileDao().insert(row(sourceGroup, "Second"))
        val archive = requireNotNull(SingboxBackupStore(source, Prefs(), context).export())

        val target = database()
        val group = target.subscriptionGroupDao().insert(SubscriptionGroup(name = "Original"))
        val original = row(group, "Saved")
        val id = target.proxyProfileDao().insert(original)
        target.proxyChainDao().replace(listOf(id))
        val prefs = Prefs()
        prefs.edit {
            it[SingboxProbeService.SELECTED_PROFILE_KEY] = id
            it[SingboxProbeService.BEAN_KEY] = original.beanBlob
        }
        val delegate = target.proxyProfileDao()
        val failing = object : ProxyProfileDao by delegate {
            var inserts = 0

            override suspend fun insert(profile: ProxyProfile): Long {
                if (++inserts == 2) throw IOException("fixture: profile write failed")
                return delegate.insert(profile)
            }
        }
        val failure = runCatching {
            SingboxBackupStore(target, prefs, context, failing).restore(archive)
        }.exceptionOrNull()
        assertTrue(failure is IOException)
        assertEquals(listOf("Original"), target.subscriptionGroupDao().getAll().map { it.name })
        assertEquals(id, target.proxyProfileDao().getByGroupId(group).single().id)
        assertEquals(listOf(id), target.proxyChainDao().getAll().map { it.profileId })
        assertEquals(id, prefs.data.first()[SingboxProbeService.SELECTED_PROFILE_KEY])
        assertTrue(original.beanBlob.contentEquals(prefs.data.first()[SingboxProbeService.BEAN_KEY]))
    }

    @Test
    fun invalidChainDoesNotDamageStoredDataOrPreventRestoringTheValidCopy() = runBlocking {
        val db = database()
        val group = db.subscriptionGroupDao().insert(SubscriptionGroup(name = "Saved"))
        val original = row(group, "Profile")
        val id = db.proxyProfileDao().insert(original)
        db.proxyChainDao().replace(listOf(id))
        val prefs = Prefs()
        prefs.edit {
            it[SingboxProbeService.SELECTED_PROFILE_KEY] = id
            it[SingboxProbeService.BEAN_KEY] = original.beanBlob
        }
        val store = SingboxBackupStore(db, prefs, context)
        val valid = requireNotNull(store.export())
        val broken = BackupSingbox(JSONObject(valid.json).put("chain", JSONArray().put(id + 100)).toString())

        assertTrue(runCatching { store.restore(broken) }.exceptionOrNull() is IllegalArgumentException)
        assertEquals(id, db.proxyProfileDao().getByGroupId(group).single().id)
        assertEquals(listOf(id), db.proxyChainDao().getAll().map { it.profileId })
        assertEquals(id, prefs.data.first()[SingboxProbeService.SELECTED_PROFILE_KEY])
        assertTrue(original.beanBlob.contentEquals(prefs.data.first()[SingboxProbeService.BEAN_KEY]))

        store.restore(valid)
        val restoredGroup = db.subscriptionGroupDao().getAll().single()
        val restored = db.proxyProfileDao().getByGroupId(restoredGroup.id).single()
        assertEquals("Saved", restoredGroup.name)
        assertEquals("Profile", restored.name)
        assertEquals(listOf(restored.id), db.proxyChainDao().getAll().map { it.profileId })
        assertEquals(restored.id, prefs.data.first()[SingboxProbeService.SELECTED_PROFILE_KEY])
        assertTrue(restored.beanBlob.contentEquals(prefs.data.first()[SingboxProbeService.BEAN_KEY]))
    }

    @Test
    fun contradictoryAutomaticPolicyAndDuplicateGroupsDoNotReplaceSavedData() = runBlocking {
        val db = database()
        val group = db.subscriptionGroupDao().insert(SubscriptionGroup(name = "Saved"))
        val original = row(group, "Profile")
        val id = db.proxyProfileDao().insert(original)
        db.proxyChainDao().replace(listOf(id))
        val prefs = Prefs()
        prefs.edit {
            it[SingboxProbeService.SELECTED_PROFILE_KEY] = id
            it[SingboxProbeService.BEAN_KEY] = original.beanBlob
        }
        val store = SingboxBackupStore(db, prefs, context)
        val valid = requireNotNull(store.export()).json
        val edits: List<(JSONObject) -> Unit> = listOf(
            { doc ->
                val groups = doc.getJSONArray("groups")
                val duplicate = JSONObject(groups.getJSONObject(0).toString()).put("profiles", JSONArray())
                groups.put(duplicate)
            },
            { doc -> doc.put("autoExcludedCountries", JSONObject().put("unknown", JSONArray().put("DE"))) },
            { doc ->
                doc.put("autoExcludedCountries", JSONObject().put((group + 1).toString(), JSONArray().put("DE")))
            },
            { doc -> doc.put("autoExcludedCountries", JSONObject().put(group.toString(), JSONArray().put("de"))) },
            { doc -> doc.put("missingPinnedProfile", true) },
            { doc ->
                val profile = doc.getJSONArray("groups").getJSONObject(0)
                    .getJSONArray("profiles").getJSONObject(0).getJSONObject("profile")
                doc.remove("selected")
                doc.put("standalone", profile).put("missingPinnedProfile", true)
            },
        )
        for (edit in edits) {
            val damaged = JSONObject(valid).also(edit)
            val failure = runCatching { store.restore(BackupSingbox(damaged.toString())) }.exceptionOrNull()
            assertTrue(failure is IllegalArgumentException)
            assertEquals("Saved", db.subscriptionGroupDao().getById(group)?.name)
            assertEquals("Profile", db.proxyProfileDao().getById(id)?.name)
            assertEquals(listOf(id), db.proxyChainDao().getAll().map { it.profileId })
            assertEquals(id, prefs.data.first()[SingboxProbeService.SELECTED_PROFILE_KEY])
            assertTrue(original.beanBlob.contentEquals(prefs.data.first()[SingboxProbeService.BEAN_KEY]))
        }
    }
}
