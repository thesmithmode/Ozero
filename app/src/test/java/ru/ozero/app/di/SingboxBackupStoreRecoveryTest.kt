package ru.ozero.app.di

import android.app.Application
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.room.Room
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import ru.ozero.app.ui.settings.engines.singbox.SingboxProbeService
import ru.ozero.corebackup.BackupSingbox
import ru.ozero.enginesingbox.SINGBOX_AUTO_GROUP_KEY
import ru.ozero.enginesingbox.SINGBOX_PINNED_PROFILE_KEY
import ru.ozero.enginesingbox.SINGBOX_PIN_IDENTITY_KEY
import ru.ozero.enginesingbox.singboxExcludedCountriesKey
import ru.ozero.singboxfmt.KryoSerializer
import ru.ozero.singboxfmt.TrojanBean
import ru.ozero.singboxroom.SingboxDatabase
import ru.ozero.singboxroom.entity.SubscriptionGroup
import java.io.IOException
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class SingboxBackupStoreRecoveryTest : SingboxBackupStoreTestFixture() {

    private class ProcessEnded : Error()

    @Test
    fun restoredPinSurvivesReopeningAndDoesNotSwitchWhenMissing() = runBlocking {
        val name = "singbox-pin-restart-${UUID.randomUUID()}"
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
            val group = db.subscriptionGroupDao().insert(SubscriptionGroup(name = "Group"))
            val pinned = row(group, "Pinned")
            val pinnedId = db.proxyProfileDao().insert(pinned)
            val alternative = KryoSerializer.deserialize<TrojanBean>(pinned.beanBlob).apply {
                serverAddress = "alternative.invalid"
            }
            db.proxyProfileDao().insert(
                row(group, "Alternative").copy(beanBlob = KryoSerializer.serialize(alternative)),
            )
            before.edit {
                it[SingboxProbeService.SELECTED_PROFILE_KEY] = pinnedId
                it[SINGBOX_PINNED_PROFILE_KEY] = pinnedId
                it[SINGBOX_AUTO_GROUP_KEY] = group
            }
            reconcileSubscriptionSelection(before, db.proxyProfileDao())
            val archive = requireNotNull(SingboxBackupStore(db, before, context).export())
            SingboxBackupStore(db, before, context).restore(archive)
            scope.coroutineContext.job.cancelAndJoin()
            db.close()

            db = open()
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val reopened = preferences(db, scope)
            val profiles = db.proxyProfileDao()
            val restoredGroup = db.subscriptionGroupDao().getAll().single().id
            val restoredPin = profiles.getByGroupId(restoredGroup).single { it.name == "Pinned" }
            val initial = reopened.data.first()
            assertEquals(restoredGroup, initial[SINGBOX_AUTO_GROUP_KEY])
            assertEquals(restoredPin.id, initial[SINGBOX_PINNED_PROFILE_KEY])
            assertEquals(restoredPin.id, initial[SingboxProbeService.SELECTED_PROFILE_KEY])
            assertTrue(restoredPin.beanBlob.contentEquals(initial[SingboxProbeService.BEAN_KEY]))
            val identity = requireNotNull(initial[SINGBOX_PIN_IDENTITY_KEY])

            profiles.delete(restoredPin)
            reconcileSubscriptionSelection(reopened, profiles)
            val missing = reopened.data.first()
            assertEquals(restoredPin.id, missing[SINGBOX_PINNED_PROFILE_KEY])
            assertEquals(restoredPin.id, missing[SingboxProbeService.SELECTED_PROFILE_KEY])
            assertEquals(identity, missing[SINGBOX_PIN_IDENTITY_KEY])
            assertNull(missing[SingboxProbeService.BEAN_KEY])
            val returnedId = profiles.insert(restoredPin.copy(id = 0))
            assertNotEquals(restoredPin.id, returnedId)
            reconcileSubscriptionSelection(reopened, profiles)
            val returned = reopened.data.first()
            assertEquals(returnedId, returned[SINGBOX_PINNED_PROFILE_KEY])
            assertEquals(returnedId, returned[SingboxProbeService.SELECTED_PROFILE_KEY])
            assertTrue(restoredPin.beanBlob.contentEquals(returned[SingboxProbeService.BEAN_KEY]))
        } finally {
            scope.coroutineContext.job.cancelAndJoin()
            db.close()
            context.deleteDatabase(name)
            file.delete()
        }
    }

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
}
