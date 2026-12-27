package ru.ozero.app.di

import android.app.Application
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.room.Room
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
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
import ru.ozero.corebackup.BackupSingbox
import ru.ozero.enginesingbox.SINGBOX_AUTO_GROUP_KEY
import ru.ozero.enginesingbox.SINGBOX_PINNED_PROFILE_KEY
import ru.ozero.enginesingbox.SINGBOX_PIN_IDENTITY_KEY
import ru.ozero.enginesingbox.singboxExcludedCountriesKey
import ru.ozero.singboxfmt.KryoSerializer
import ru.ozero.singboxfmt.ShadowsocksBean
import ru.ozero.singboxfmt.TrojanBean
import ru.ozero.singboxroom.SingboxDatabase
import ru.ozero.singboxroom.entity.ProxyProfile
import ru.ozero.singboxroom.entity.SubscriptionGroup
import java.io.IOException
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class SingboxBackupStoreTest {
    private val databases = mutableListOf<SingboxDatabase>()
    private val context: Application get() = RuntimeEnvironment.getApplication()

    private fun database(): SingboxDatabase = Room.inMemoryDatabaseBuilder(
        RuntimeEnvironment.getApplication(), SingboxDatabase::class.java,
    ).allowMainThreadQueries().build().also { databases.add(it) }

    @After
    fun close() {
        databases.forEach { it.close() }
    }

    private class Prefs : DataStore<Preferences> {
        private val current = MutableStateFlow(emptyPreferences())
        override val data: Flow<Preferences> = current
        var failWrites = false
        var failWritesAfterNextSave = false
        var failOnceAfterSaving: ((Preferences) -> Preferences)? = null
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
            if (failWrites) throw IOException("fixture: disk full")
            val next = transform(current.value)
            current.value = next
            if (failWritesAfterNextSave) {
                failWritesAfterNextSave = false
                failWrites = true
            }
            val lateFailure = failOnceAfterSaving
            if (lateFailure != null) {
                failOnceAfterSaving = null
                current.value = lateFailure(next)
                throw IOException("fixture: save completed before the failure was observed")
            }
            return next
        }
    }

    private fun row(group: Long, name: String) = ProxyProfile(
        groupId = group, name = name, protocolType = 2, latencyMs = 42,
        beanBlob = KryoSerializer.serialize(
            TrojanBean().apply {
                serverAddress = "fixture.invalid"
                serverPort = 443
                password = "synthetic-fixture"
                this.name = name
            },
        ),
    )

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
            it[SingboxProbeService.SELECTED_PROFILE_KEY] = -1L
            it[SINGBOX_AUTO_GROUP_KEY] = b
            it[SINGBOX_PINNED_PROFILE_KEY] = profile
            it[singboxExcludedCountriesKey(a)] = setOf("DE")
            it[singboxExcludedCountriesKey(b)] = setOf("JP")
        }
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
    fun brokenReferencesAndPreferencesFailureLeaveExistingDatabaseUntouched() = runBlocking {
        val db = database()
        val group = db.subscriptionGroupDao().insert(SubscriptionGroup(name = "Original"))
        val item = db.proxyProfileDao().insert(row(group, "Keep"))
        db.proxyChainDao().replace(listOf(item))
        val prefs = Prefs()
        prefs.edit { it[SingboxProbeService.SELECTED_PROFILE_KEY] = -1L }
        val store = SingboxBackupStore(db, prefs, context)
        val valid = requireNotNull(store.export())
        val missingGroup = BackupSingbox(JSONObject(valid.json).put("autoGroup", group + 300L).toString())
        val missingPin = BackupSingbox(JSONObject(valid.json).put("pinnedProfile", item + 300L).toString())
        val invalidExclusions = BackupSingbox(JSONObject(valid.json).put("autoExcludedCountries", "bad").toString())
        assertTrue(runCatching { store.restore(invalidExclusions) }.exceptionOrNull() is IllegalArgumentException)
        assertTrue(runCatching { store.restore(missingGroup) }.exceptionOrNull() is IllegalArgumentException)
        assertTrue(runCatching { store.restore(missingPin) }.exceptionOrNull() is IllegalArgumentException)
        val missing = BackupSingbox(JSONObject(valid.json).put("selected", item + 300L).toString())
        assertTrue(runCatching { store.restore(missing) }.exceptionOrNull() is IllegalArgumentException)
        prefs.failWrites = true
        assertTrue(runCatching { store.restore(valid) }.exceptionOrNull() is IOException)
        assertEquals("Original", db.subscriptionGroupDao().getById(group)?.name)
        assertEquals("Keep", db.proxyProfileDao().getById(item)?.name)
        assertEquals(listOf(item), db.proxyChainDao().getAll().map { it.profileId })
        assertEquals(-1L, prefs.data.first()[SingboxProbeService.SELECTED_PROFILE_KEY])

        val target = database()
        val targetPrefs = Prefs()
        SingboxBackupStore(target, targetPrefs, context).restore(valid)
        assertEquals(-1L, targetPrefs.data.first()[SingboxProbeService.SELECTED_PROFILE_KEY])
        assertNull(targetPrefs.data.first()[SingboxProbeService.BEAN_KEY])
    }

    @Test
    fun aReportedFailureAfterPreferenceCommitCompensatesOnlyTheRestoreItself() = runBlocking {
        val db = database()
        val prefs = Prefs()
        val store = SingboxBackupStore(db, prefs, context)
        val group = db.subscriptionGroupDao().insert(SubscriptionGroup(name = "Old"))
        val row = row(group, "Known")
        val oldId = db.proxyProfileDao().insert(row)
        prefs.edit {
            it[SingboxProbeService.SELECTED_PROFILE_KEY] = oldId
            it[SingboxProbeService.BEAN_KEY] = row.beanBlob
        }
        val backup = requireNotNull(store.export())
        prefs.edit {
            it[SINGBOX_AUTO_GROUP_KEY] = group
            it[SINGBOX_PINNED_PROFILE_KEY] = oldId
            it[singboxExcludedCountriesKey(group)] = setOf("DE")
        }
        prefs.failOnceAfterSaving = { it }
        assertTrue(runCatching { store.restore(backup) }.exceptionOrNull() is IOException)
        val afterRollback = prefs.data.first()
        assertEquals(group, afterRollback[SINGBOX_AUTO_GROUP_KEY])
        assertEquals(oldId, afterRollback[SINGBOX_PINNED_PROFILE_KEY])
        assertEquals(setOf("DE"), afterRollback[singboxExcludedCountriesKey(group)])
        assertEquals(oldId, afterRollback[SingboxProbeService.SELECTED_PROFILE_KEY])
        assertTrue(row.beanBlob.contentEquals(afterRollback[SingboxProbeService.BEAN_KEY]))
        assertEquals(oldId, db.proxyProfileDao().getByGroupId(group).single().id)

        // A later selection belongs to the user, not to this unsuccessful restore.
        prefs.failOnceAfterSaving = { written ->
            written.toMutablePreferences().apply {
                this[SingboxProbeService.SELECTED_PROFILE_KEY] = -1L
                remove(SingboxProbeService.BEAN_KEY)
            }
        }
        assertTrue(runCatching { store.restore(backup) }.exceptionOrNull() is IOException)
        val newer = prefs.data.first()
        assertEquals(-1L, newer[SingboxProbeService.SELECTED_PROFILE_KEY])
        assertNull(newer[SingboxProbeService.BEAN_KEY])
        assertEquals(oldId, db.proxyProfileDao().getByGroupId(group).single().id)
    }

    private class ProcessEnded : Error()

    @Test
    fun restartAfterPreferencesCommitAndSQLiteRollbackRecoversBeforeFirstRead() = runBlocking {
        verifyInterruptedRestore(committed = false)
    }

    @Test
    fun restartAfterBothStoresCommitKeepsNewSelectionEvenBeforeHousekeeping() = runBlocking {
        verifyInterruptedRestore(committed = true)
    }

    @Test
    fun restartDoesNotReplaceAnIndependentSelectionWithAnOldRestore() = runBlocking {
        verifyInterruptedRestore(committed = false, independentSelection = true)
    }

    private suspend fun verifyInterruptedRestore(committed: Boolean, independentSelection: Boolean = false) {
        val name = "singbox-restart-${UUID.randomUUID()}"
        val file = context.cacheDir.resolve("$name.preferences_pb")
        fun open() = Room.databaseBuilder(context, SingboxDatabase::class.java, name).allowMainThreadQueries().build()
        fun preferences(database: SingboxDatabase, scope: CoroutineScope) = PreferenceDataStoreFactory.create(
            migrations = listOf(SingboxRestoreRecovery(database.restoreCommitDao())),
            scope = scope,
            produceFile = { file },
        )
        var db = open()
        var scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val before = preferences(db, scope)
            val group = db.subscriptionGroupDao().insert(SubscriptionGroup(name = "Saved group"))
            val item = row(group, "Saved choice")
            val old = db.proxyProfileDao().insert(item)
            before.edit {
                it[SingboxProbeService.SELECTED_PROFILE_KEY] = old
                it[SingboxProbeService.BEAN_KEY] = item.beanBlob
            }
            val backup = requireNotNull(SingboxBackupStore(db, before, context).export())
            var writes = 0
            val cut = object : DataStore<Preferences> by before {
                override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
                    writes++
                    if (committed && writes == 2) throw ProcessEnded()
                    val result = before.updateData(transform)
                    if (!committed && writes == 1) throw ProcessEnded()
                    return result
                }
            }
            val error = runCatching { SingboxBackupStore(db, cut, context).restore(backup) }.exceptionOrNull()
            assertTrue(error is ProcessEnded)
            val staged = requireNotNull(before.data.first()[SingboxProbeService.SELECTED_PROFILE_KEY])
            assertNotEquals(old, staged)
            if (independentSelection) {
                before.edit {
                    it[SingboxProbeService.SELECTED_PROFILE_KEY] = -1L
                    it.remove(SingboxProbeService.BEAN_KEY)
                }
            }
            // Reopen the actual files in another scope. No catch/compensating code saw the process cutoff.
            scope.coroutineContext.job.cancelAndJoin()
            db.close()
            db = open()
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val first = preferences(db, scope).data.first()
            val persistedGroup = db.subscriptionGroupDao().getAll().single()
            val profile = db.proxyProfileDao().getByGroupId(persistedGroup.id).single()
            assertEquals(if (committed) staged else old, profile.id)
            assertEquals(if (independentSelection) -1L else profile.id, first[SingboxProbeService.SELECTED_PROFILE_KEY])
            if (independentSelection) {
                assertNull(first[SingboxProbeService.BEAN_KEY])
            } else {
                assertTrue(profile.beanBlob.contentEquals(first[SingboxProbeService.BEAN_KEY]))
            }
            assertFalse(first.asMap().keys.any { it.name.startsWith("restore.pending.") })
        } finally {
            scope.coroutineContext.job.cancelAndJoin()
            db.close()
            context.deleteDatabase(name)
            file.delete()
        }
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
    fun incompleteOrContradictoryImportsNeverReplaceTheExistingSelection() = runBlocking {
        val db = database()
        val original = db.subscriptionGroupDao().insert(SubscriptionGroup(name = "Keep"))
        val row = row(original, "Current")
        val savedId = db.proxyProfileDao().insert(row)
        val prefs = Prefs()
        prefs.edit {
            it[SingboxProbeService.SELECTED_PROFILE_KEY] = savedId
            it[SingboxProbeService.BEAN_KEY] = row.beanBlob
        }
        db.proxyChainDao().replace(listOf(savedId))
        val store = SingboxBackupStore(db, prefs, context)
        val valid = requireNotNull(store.export()).json
        fun group(doc: JSONObject) = doc.getJSONArray("groups").getJSONObject(0)
        fun rows(doc: JSONObject) = group(doc).getJSONArray("profiles")
        val edits: List<(JSONObject) -> Unit> = listOf(
            { doc -> doc.put("chain", JSONArray().put(savedId + 1)) },
            { doc -> doc.put("selected", savedId.toString()) },
            { doc -> doc.put("standalone", rows(doc).getJSONObject(0).getJSONObject("profile")) },
            { doc -> group(doc).put("url", "unfinished subscription address") },
            { doc -> rows(doc).put(JSONObject(rows(doc).getJSONObject(0).toString())) },
            { doc -> rows(doc).getJSONObject(0).put("id", 0) },
        )
        for (edit in edits) {
            val edited = JSONObject(valid).also(edit)
            val failed = runCatching { store.restore(BackupSingbox(edited.toString())) }.exceptionOrNull()
            assertTrue(failed is IllegalArgumentException)
            assertEquals("Keep", db.subscriptionGroupDao().getById(original)?.name)
            assertEquals("Current", db.proxyProfileDao().getById(savedId)?.name)
            assertEquals(listOf(savedId), db.proxyChainDao().getAll().map { it.profileId })
            assertEquals(savedId, prefs.data.first()[SingboxProbeService.SELECTED_PROFILE_KEY])
            assertTrue(row.beanBlob.contentEquals(prefs.data.first()[SingboxProbeService.BEAN_KEY]))
        }
    }

    @Test
    fun recoveryIgnoresMissingOrStaleTokensAndPreservesChangedCredentials() = runBlocking {
        val db = database()
        val recovery = SingboxRestoreRecovery(db.restoreCommitDao())
        val prefs = Prefs()
        val original = byteArrayOf(1, 2)
        val restored = byteArrayOf(3, 4)
        val independent = byteArrayOf(5, 6)
        prefs.edit {
            it[SingboxProbeService.SELECTED_PROFILE_KEY] = 10L
            it[SingboxProbeService.BEAN_KEY] = original
        }
        val clean = prefs.data.first()
        assertFalse(recovery.shouldMigrate(clean))
        assertEquals(clean, recovery.migrate(clean))

        prefs.edit { SingboxRestoreRecovery.stage(it, "pending", RestoredSelection(20L, restored)) }
        val pending = prefs.data.first()
        assertTrue(recovery.shouldMigrate(pending))
        val staleFinish = pending.toMutablePreferences()
        SingboxRestoreRecovery.finish(staleFinish, "another", committed = false)
        assertEquals(pending, staleFinish)

        // The same profile ID can acquire different credentials after staging.
        prefs.edit { it[SingboxProbeService.BEAN_KEY] = independent }
        val recovered = recovery.migrate(prefs.data.first())
        assertEquals(20L, recovered[SingboxProbeService.SELECTED_PROFILE_KEY])
        assertTrue(independent.contentEquals(recovered[SingboxProbeService.BEAN_KEY]))
        assertFalse(recovery.shouldMigrate(recovered))
        assertFalse(recovered.asMap().keys.any { it.name.startsWith("restore.pending.") })
    }

    @Test
    fun recoveryRestoresAbsentSelectionAndHandlesNullCredentials() = runBlocking {
        val db = database()
        val recovery = SingboxRestoreRecovery(db.restoreCommitDao())
        val prefs = Prefs()
        prefs.edit { SingboxRestoreRecovery.stage(it, "uncommitted", RestoredSelection(-1L, null)) }
        val rolledBack = recovery.migrate(prefs.data.first())
        assertNull(rolledBack[SingboxProbeService.SELECTED_PROFILE_KEY])
        assertNull(rolledBack[SingboxProbeService.BEAN_KEY])
        assertFalse(recovery.shouldMigrate(rolledBack))

        prefs.edit { SingboxRestoreRecovery.stage(it, "committed", RestoredSelection(-1L, null)) }
        db.restoreCommitDao().record(ru.ozero.singboxroom.entity.RestoreCommit("committed"))
        val committed = recovery.migrate(prefs.data.first())
        assertEquals(-1L, committed[SingboxProbeService.SELECTED_PROFILE_KEY])
        assertNull(committed[SingboxProbeService.BEAN_KEY])
        assertFalse(recovery.shouldMigrate(committed))
    }

    @Test
    fun failedCompensationKeepsJournalForRecoveryAndReportsBothFailures() = runBlocking {
        val db = database()
        val group = db.subscriptionGroupDao().insert(SubscriptionGroup(name = "Original"))
        val profile = row(group, "Original")
        val id = db.proxyProfileDao().insert(profile)
        val prefs = Prefs()
        prefs.edit {
            it[SingboxProbeService.SELECTED_PROFILE_KEY] = id
            it[SingboxProbeService.BEAN_KEY] = profile.beanBlob
        }
        val store = SingboxBackupStore(db, prefs, context)
        val archive = requireNotNull(store.export())
        prefs.failOnceAfterSaving = { saved ->
            prefs.failWrites = true
            saved
        }
        val failure = runCatching { store.restore(archive) }.exceptionOrNull()
        assertTrue(failure is IOException)
        assertTrue(requireNotNull(failure).suppressed.single() is IOException)
        assertEquals(id, db.proxyProfileDao().getByGroupId(group).single().id)
        prefs.failWrites = false
        val recovery = SingboxRestoreRecovery(db.restoreCommitDao())
        assertTrue(recovery.shouldMigrate(prefs.data.first()))
        val recovered = recovery.migrate(prefs.data.first())
        assertEquals(id, recovered[SingboxProbeService.SELECTED_PROFILE_KEY])
        assertTrue(profile.beanBlob.contentEquals(recovered[SingboxProbeService.BEAN_KEY]))
        assertFalse(recovery.shouldMigrate(recovered))
    }

    @Test
    fun oversizedUtf8ArchiveAndCorruptLocalBlobLeaveExistingDataUntouched() = runBlocking {
        val db = database()
        val group = db.subscriptionGroupDao().insert(SubscriptionGroup(name = "Keep"))
        val id = db.proxyProfileDao().insert(row(group, "Corrupt").copy(beanBlob = byteArrayOf(1, 2, 3)))
        val prefs = Prefs()
        val store = SingboxBackupStore(db, prefs, context)
        assertTrue(runCatching { store.export() }.isFailure)
        val oversized = "é".repeat(ru.ozero.corebackup.AppBackupSerializer.MAX_BACKUP_BYTES / 2 + 1)
        val failure = runCatching { store.restore(BackupSingbox(oversized)) }.exceptionOrNull()
        assertTrue(failure is IllegalArgumentException)
        assertEquals("Sing-box backup is too large", failure?.message)
        assertEquals("Corrupt", db.proxyProfileDao().getById(id)?.name)
        assertNull(prefs.data.first()[SingboxProbeService.SELECTED_PROFILE_KEY])
    }

    @Test
    fun committedRestoreSurvivesJournalCleanupFailure() = runBlocking {
        val db = database()
        val group = db.subscriptionGroupDao().insert(SubscriptionGroup(name = "Original"))
        val id = db.proxyProfileDao().insert(row(group, "Original"))
        val prefs = Prefs()
        prefs.edit { it[SingboxProbeService.SELECTED_PROFILE_KEY] = id }
        val store = SingboxBackupStore(db, prefs, context)
        val archive = requireNotNull(store.export())
        prefs.failWritesAfterNextSave = true
        store.restore(archive)
        val restoredGroup = db.subscriptionGroupDao().getAll().single()
        val restored = db.proxyProfileDao().getByGroupId(restoredGroup.id).single()
        val recovery = SingboxRestoreRecovery(db.restoreCommitDao())
        val pending = prefs.data.first()
        assertNotEquals(id, restored.id)
        assertEquals(db.restoreCommitDao().latest(), pending[stringPreferencesKey("restore.pending.token")])
        assertTrue(recovery.shouldMigrate(pending))
        val recovered = recovery.migrate(pending)
        assertEquals(restored.id, recovered[SingboxProbeService.SELECTED_PROFILE_KEY])
        assertTrue(restored.beanBlob.contentEquals(recovered[SingboxProbeService.BEAN_KEY]))
        assertFalse(recovery.shouldMigrate(recovered))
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
