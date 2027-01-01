package ru.ozero.app.di

import android.app.Application
import androidx.datastore.preferences.core.edit
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import ru.ozero.app.ui.settings.engines.singbox.SingboxProbeService
import ru.ozero.corebackup.BackupSingbox
import ru.ozero.enginesingbox.SINGBOX_PINNED_PROFILE_KEY
import ru.ozero.singboxfmt.KryoSerializer
import ru.ozero.singboxfmt.ShadowsocksBean
import ru.ozero.singboxfmt.TrojanBean
import ru.ozero.singboxroom.dao.ProxyProfileDao
import ru.ozero.singboxroom.entity.ProxyProfile
import ru.ozero.singboxroom.entity.SubscriptionGroup
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class SingboxBackupStoreFailureTest : SingboxBackupStoreTestFixture() {
    @Test
    fun emptyCatalogCannotSilentlyDiscardAPinWithoutASelection() = runBlocking {
        val prefs = Prefs()
        val store = SingboxBackupStore(database(), prefs, context)
        prefs.edit { it[SINGBOX_PINNED_PROFILE_KEY] = 77L }

        val failure = runCatching { store.export() }.exceptionOrNull()
        assertTrue(failure is IllegalArgumentException)
        assertEquals(77L, prefs.data.first()[SINGBOX_PINNED_PROFILE_KEY])

        prefs.edit { it.remove(SINGBOX_PINNED_PROFILE_KEY) }
        assertNull(store.export())
    }

    @Test
    fun lostSelectedRowBeforePreferenceCommitRollsBackCatalogAndChainAndAllowsRetry() = runBlocking {
        val source = database()
        val incoming = source.subscriptionGroupDao().insert(SubscriptionGroup(name = "Imported"))
        val selected = source.proxyProfileDao().insert(row(incoming, "Incoming"))
        val sourcePrefs = Prefs()
        sourcePrefs.edit { it[SingboxProbeService.SELECTED_PROFILE_KEY] = selected }
        val archive = requireNotNull(SingboxBackupStore(source, sourcePrefs, context).export())

        val target = database()
        val original = target.subscriptionGroupDao().insert(SubscriptionGroup(name = "Original"))
        val profiles = target.proxyProfileDao()
        val saved = row(original, "Saved")
        val previous = profiles.insert(saved)
        target.proxyChainDao().replace(listOf(previous))
        val prefs = Prefs()
        prefs.edit {
            it[SingboxProbeService.SELECTED_PROFILE_KEY] = previous
            it[SingboxProbeService.BEAN_KEY] = saved.beanBlob
        }
        val disappearing = object : ProxyProfileDao by profiles {
            override suspend fun insert(profile: ProxyProfile): Long {
                val id = profiles.insert(profile)
                profiles.deleteByIds(listOf(id))
                return id
            }
        }

        val failure = runCatching {
            SingboxBackupStore(target, prefs, context, disappearing).restore(archive)
        }.exceptionOrNull()
        assertTrue(failure is IllegalArgumentException)
        assertEquals(original, target.subscriptionGroupDao().getAll().single().id)
        assertEquals(previous, profiles.getByGroupId(original).single().id)
        assertEquals(listOf(previous), target.proxyChainDao().getAll().map { it.profileId })
        assertEquals(previous, prefs.data.first()[SingboxProbeService.SELECTED_PROFILE_KEY])
        assertTrue(saved.beanBlob.contentEquals(prefs.data.first()[SingboxProbeService.BEAN_KEY]))

        SingboxBackupStore(target, prefs, context).restore(archive)
        val restored = profiles.getByGroupId(target.subscriptionGroupDao().getAll().single().id).single()
        assertEquals("Incoming", restored.name)
        assertTrue(target.proxyChainDao().getAll().isEmpty())
        assertEquals(restored.id, prefs.data.first()[SingboxProbeService.SELECTED_PROFILE_KEY])
        assertTrue(restored.beanBlob.contentEquals(prefs.data.first()[SingboxProbeService.BEAN_KEY]))
    }

    @Test
    fun legacyGroupsWithoutIdsKeepSelectedProfileAndChain() = runBlocking {
        val source = database()
        val firstGroup = source.subscriptionGroupDao().insert(SubscriptionGroup(name = "First"))
        val secondGroup = source.subscriptionGroupDao().insert(SubscriptionGroup(name = "Second"))
        val first = source.proxyProfileDao().insert(row(firstGroup, "First profile"))
        val second = source.proxyProfileDao().insert(row(secondGroup, "Selected profile"))
        source.proxyChainDao().replace(listOf(second, first))
        val sourcePrefs = Prefs()
        sourcePrefs.edit { it[SingboxProbeService.SELECTED_PROFILE_KEY] = second }
        val archive = JSONObject(requireNotNull(SingboxBackupStore(source, sourcePrefs, context).export()).json)
        val groups = archive.getJSONArray("groups")
        for (index in 0 until groups.length()) groups.getJSONObject(index).remove("id")

        val target = database()
        val oldGroup = target.subscriptionGroupDao().insert(SubscriptionGroup(id = 100, name = "Old"))
        target.proxyProfileDao().insert(row(oldGroup, "Old profile").copy(id = 100))
        val prefs = Prefs()
        SingboxBackupStore(target, prefs, context).restore(BackupSingbox(archive.toString()))

        val restoredGroups = target.subscriptionGroupDao().getAll()
        val restoredFirst = target.proxyProfileDao()
            .getByGroupId(restoredGroups.single { it.name == "First" }.id).single()
        val restoredSecond = target.proxyProfileDao()
            .getByGroupId(restoredGroups.single { it.name == "Second" }.id).single()
        assertEquals(setOf("First", "Second"), restoredGroups.map { it.name }.toSet())
        assertEquals("First profile", restoredFirst.name)
        assertEquals("Selected profile", restoredSecond.name)
        assertEquals("synthetic-fixture", KryoSerializer.deserialize<TrojanBean>(restoredSecond.beanBlob).password)
        assertEquals(listOf(restoredSecond.id, restoredFirst.id), target.proxyChainDao().getAll().map { it.profileId })
        assertEquals(restoredSecond.id, prefs.data.first()[SingboxProbeService.SELECTED_PROFILE_KEY])
        assertTrue(restoredSecond.beanBlob.contentEquals(prefs.data.first()[SingboxProbeService.BEAN_KEY]))
    }

    @Test
    fun partialProfileWriteRollsBackDatabaseAndLeavesSelectionIntact() = runBlocking {
        val source = database()
        val sourceGroup = source.subscriptionGroupDao().insert(SubscriptionGroup(name = "Imported"))
        val remote = source.subscriptionGroupDao().insert(
            SubscriptionGroup(name = "Subscription", subscriptionUrl = "https://fixture.invalid/list"),
        )
        val first = source.proxyProfileDao().insert(row(sourceGroup, "First"))
        val shadowsocks = ShadowsocksBean().apply {
            name = "Second"
            serverAddress = "saved.invalid"
            serverPort = 8443
        }
        val second = source.proxyProfileDao().insert(
            row(remote, "Second").copy(protocolType = 3, beanBlob = KryoSerializer.serialize(shadowsocks)),
        )
        source.proxyChainDao().replace(listOf(second, first))
        val sourcePrefs = Prefs()
        sourcePrefs.edit { it[SingboxProbeService.SELECTED_PROFILE_KEY] = second }
        val archive = requireNotNull(SingboxBackupStore(source, sourcePrefs, context).export())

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

        SingboxBackupStore(target, prefs, context).restore(archive)
        val groups = target.subscriptionGroupDao().getAll()
        val restoredFirst = target.proxyProfileDao().getByGroupId(groups.single { it.name == "Imported" }.id).single()
        val restoredSecond = target.proxyProfileDao()
            .getByGroupId(groups.single { it.name == "Subscription" }.id).single()
        assertEquals(2, restoredFirst.protocolType)
        assertEquals(3, restoredSecond.protocolType)
        val restoredBean = KryoSerializer.deserialize<ShadowsocksBean>(restoredSecond.beanBlob)
        assertEquals("saved.invalid", restoredBean.serverAddress)
        assertEquals(8443, restoredBean.serverPort)
        assertEquals(listOf(restoredSecond.id, restoredFirst.id), target.proxyChainDao().getAll().map { it.profileId })
        assertEquals(restoredSecond.id, prefs.data.first()[SingboxProbeService.SELECTED_PROFILE_KEY])
        assertTrue(restoredSecond.beanBlob.contentEquals(prefs.data.first()[SingboxProbeService.BEAN_KEY]))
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
            { doc -> doc.put("pinnedProfile", id).put("selected", -1L) },
            { doc ->
                doc.remove("selected")
                doc.put("pinnedProfile", id)
            },
            { doc -> doc.put("missingPinnedProfile", true) },
            { doc ->
                doc.remove("selected")
                doc.put("missingPinnedProfile", false)
            },
            { doc ->
                doc.remove("selected")
                doc.put("pinnedProfile", id).put("missingPinnedProfile", true)
            },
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
