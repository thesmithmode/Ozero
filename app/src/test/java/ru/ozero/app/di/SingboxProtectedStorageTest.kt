package ru.ozero.app.di

import android.app.Application
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.byteArrayPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.room.Room
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import ru.ozero.app.ui.settings.engines.singbox.SingboxProbeService
import ru.ozero.commoncrypto.AesGcmAtRestCipher
import ru.ozero.singboxfmt.EnterpriseVpnBean
import ru.ozero.singboxfmt.KryoSerializer
import ru.ozero.singboxfmt.TrojanBean
import ru.ozero.singboxroom.SingboxDatabase
import ru.ozero.singboxroom.entity.ProxyProfile
import ru.ozero.singboxroom.entity.SubscriptionGroup
import javax.crypto.spec.SecretKeySpec

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class SingboxProtectedStorageTest {
    private val db = Room.inMemoryDatabaseBuilder(
        RuntimeEnvironment.getApplication(), SingboxDatabase::class.java,
    ).allowMainThreadQueries().build()
    private val raw = db.proxyProfileDao()
    private val cipher = FixtureCipher()
    private val dao = ProtectedProxyProfileDao(raw, cipher)
    private val secret = "synthetic-password".toByteArray()

    @After fun close() = db.close()

    @Test fun productionCipherRoundTripsAndRejectsTampering() {
        val real = AesGcmAtRestCipher(SecretKeySpec(ByteArray(32) { it.toByte() }, "AES"))
        val codec = ProfileBlobStorage(object : ProfileBlobCipher {
            override fun encrypt(bytes: ByteArray): ByteArray = real.encrypt(bytes)
            override fun decrypt(bytes: ByteArray): ByteArray = real.decrypt(bytes)
        })
        val stored = codec.seal(secret)
        assertFalse(stored.toList().windowed(secret.size).contains(secret.toList()))
        assertTrue(codec.open(stored).contentEquals(secret))
        stored[stored.lastIndex] = (stored.last().toInt() xor 1).toByte()
        try {
            codec.open(stored)
            fail("Corrupt ciphertext must not be accepted")
        } catch (_: javax.crypto.AEADBadTagException) { }
        assertTrue(codec.open(codec.seal(byteArrayOf())).isEmpty())
    }

    @Test fun roomWritesAreProtectedAndAllReadsReturnOriginalBytes() = runBlocking {
        val group = db.subscriptionGroupDao().insert(SubscriptionGroup(name = "Fixture"))
        val id = dao.insert(ProxyProfile(groupId = group, name = "Fixture", protocolType = 1, beanBlob = secret))
        assertFalse(raw.getById(id)!!.beanBlob.toList().windowed(secret.size).contains(secret.toList()))
        assertTrue(dao.getById(id)!!.beanBlob.contentEquals(secret))
        assertTrue(dao.getAllFlow().first().single().beanBlob.contentEquals(secret))
        assertEquals(1, dao.updateProbeResultIfCurrent(id, 1, secret, 42, null, 1))
        assertEquals(0, dao.updateProbeResultIfCurrent(id, 1, byteArrayOf(9), 7, null, 2))
        dao.update(dao.getById(id)!!.copy(beanBlob = "new-secret".toByteArray()))
        assertFalse(raw.getById(id)!!.beanBlob.contentEquals("new-secret".toByteArray()))
    }

    @Test fun bothEnterpriseProtocolsProtectStoredCredentialsAndSelection() = runBlocking {
        val group = db.subscriptionGroupDao().insert(SubscriptionGroup(name = "Fixture"))
        val backing = MemoryPrefs()
        val prefs = ProtectedSingboxPreferences(backing, cipher)
        for (protocol in listOf("openconnect", "ikev2")) {
            val bean = EnterpriseVpnBean().apply {
                this.protocol = protocol
                serverAddress = "192.0.2.1"
                serverName = "vpn.example.org"
                serverPort = 500
                username = "synthetic-user"
                password = "synthetic-password"
            }
            val blob = KryoSerializer.serialize(bean)
            val id = dao.insert(ProxyProfile(groupId = group, name = protocol, protocolType = 7, beanBlob = blob))
            prefs.edit {
                it[SingboxProbeService.SELECTED_PROFILE_KEY] = id
                it[SingboxProbeService.BEAN_KEY] = blob
            }
            assertFalse(raw.getById(id)!!.beanBlob.contentEquals(blob))
            assertFalse(backing.data.first()[SingboxProbeService.BEAN_KEY]!!.contentEquals(blob))
            val recovered = KryoSerializer.deserialize<EnterpriseVpnBean>(dao.getById(id)!!.beanBlob)
            assertEquals(protocol, recovered.protocol)
            assertEquals("synthetic-password", recovered.password)
            assertTrue(prefs.data.first()[SingboxProbeService.BEAN_KEY]!!.contentEquals(blob))
        }
    }

    @Test fun legacyRowsRemainReadableAndWriteFailureNeverPersistsPlaintext() = runBlocking {
        val group = db.subscriptionGroupDao().insert(SubscriptionGroup(name = "Fixture"))
        val id = raw.insert(ProxyProfile(groupId = group, name = "Legacy", protocolType = 1, beanBlob = secret))
        assertTrue(dao.getById(id)!!.beanBlob.contentEquals(secret))
        cipher.fail = true
        try {
            dao.insert(ProxyProfile(groupId = group, name = "New", protocolType = 1, beanBlob = secret))
            fail("A cipher failure must abort insertion")
        } catch (_: IllegalStateException) { }
        assertEquals(1, raw.countByGroupId(group))
    }

    @Test fun preferencesProtectSelectionAndRestoreJournalAndRemainComparable() = runBlocking {
        val backing = MemoryPrefs()
        val store = ProtectedSingboxPreferences(backing, cipher)
        val journal = byteArrayPreferencesKey("restore.pending.new.bean")
        store.edit {
            it[SingboxProbeService.BEAN_KEY] = secret
            it[journal] = secret
        }
        val persisted = backing.data.first()
        assertFalse(persisted[SingboxProbeService.BEAN_KEY]!!.toList().windowed(secret.size).contains(secret.toList()))
        assertTrue(persisted[SingboxProbeService.BEAN_KEY]!!.contentEquals(persisted[journal]))
        assertTrue(store.data.first()[SingboxProbeService.BEAN_KEY]!!.contentEquals(secret))
        assertTrue(store.data.first()[journal]!!.contentEquals(secret))
        cipher.fail = true
        try {
            store.edit { it[SingboxProbeService.BEAN_KEY] = "new-secret".toByteArray() }
            fail("A cipher failure must abort the update")
        } catch (_: IllegalStateException) { }
        assertTrue(
            backing.data.first()[SingboxProbeService.BEAN_KEY]!!.contentEquals(persisted[SingboxProbeService.BEAN_KEY]),
        )
    }

    @Test fun presetPresentationMatchesPlainSourceWithoutRewritingItsProtectedUrl() = runBlocking {
        val rawGroups = db.subscriptionGroupDao()
        val groups = ProtectedSubscriptionGroupDao(rawGroups, cipher)
        val url = "https://preset.example/sub"
        val migratedUrl = "https://mirror.example/sub"
        val id = groups.insert(SubscriptionGroup(name = "Original", subscriptionUrl = url, isBuiltin = true))
        val sealed = rawGroups.getById(id)!!.subscriptionUrl
        assertFalse(sealed == url)

        groups.updateBuiltinPresentation(id, url, "Updated", 4)
        assertEquals("Updated", groups.getById(id)!!.name)
        assertEquals(sealed, rawGroups.getById(id)!!.subscriptionUrl)
        assertEquals(1, groups.migrateBuiltinUrl(id, url, migratedUrl, 0L))

        groups.updateBuiltinPresentation(id, url, "Stale", 0)
        groups.updateBuiltinPresentation(-1L, url, "Missing", 0)
        assertEquals("Updated", groups.getById(id)!!.name)
        assertEquals(4, groups.getById(id)!!.userOrder)
        assertEquals(migratedUrl, groups.getById(id)!!.subscriptionUrl)
    }

    @Test fun retiredPresetDeletionChecksTheCurrentProtectedSource() = runBlocking {
        val rawGroups = db.subscriptionGroupDao()
        val groups = ProtectedSubscriptionGroupDao(rawGroups, cipher)
        val original = "https://preset.example/sub"
        val mirror = "https://mirror.example/sub"
        val id = groups.insert(SubscriptionGroup(name = "Original", subscriptionUrl = original, isBuiltin = true))
        val snapshot = groups.getById(id)!!
        assertEquals(1, groups.migrateBuiltinUrl(id, original, mirror, 0L))

        assertNull(groups.deleteBuiltinGroupWithProfiles(snapshot))
        assertEquals(mirror, groups.getById(id)!!.subscriptionUrl)
        assertFalse(rawGroups.getById(id)!!.subscriptionUrl == mirror)

        assertEquals(emptyList<Long>(), groups.deleteBuiltinGroupWithProfiles(groups.getById(id)!!))
        assertNull(rawGroups.getById(id))
    }

    @Test fun protectedBuiltinMigrationRejectsMissingStaleAndOccupiedDestinations() = runBlocking {
        val rawGroups = db.subscriptionGroupDao()
        val groups = ProtectedSubscriptionGroupDao(rawGroups, cipher)
        val source = "https://source.example/sub"
        val destination = "https://destination.example/sub"
        val id = groups.insert(SubscriptionGroup(name = "Source", subscriptionUrl = source, isBuiltin = true))
        val original = rawGroups.getById(id)!!
        val occupiedId = groups.insert(SubscriptionGroup(name = "Occupied", subscriptionUrl = destination))

        assertEquals(0, groups.migrateBuiltinUrl(-1, source, destination, 0))
        assertEquals(0, groups.migrateBuiltinUrl(id, "https://stale.example/sub", "https://free.example/sub", 0))
        assertEquals(0, groups.migrateBuiltinUrl(id, source, destination, 0))
        assertEquals(0, groups.migrateBuiltinUrl(id, source, "https://free.example/sub", 1))
        assertEquals(original, rawGroups.getById(id))
        assertNull(
            groups.insertBuiltinIfAbsent(
                SubscriptionGroup(name = "Duplicate", subscriptionUrl = destination, isBuiltin = true),
            ),
        )
        assertEquals(2, rawGroups.count())

        rawGroups.delete(rawGroups.getById(occupiedId)!!)
        assertEquals(1, groups.migrateBuiltinUrl(id, source, destination, 0))
        assertEquals(destination, groups.getById(id)!!.subscriptionUrl)
        assertEquals(1L, groups.getById(id)!!.refreshGeneration)
        assertFalse(rawGroups.getById(id)!!.subscriptionUrl == destination)
    }

    @Test fun protectedBuiltinDeletionRequiresExistingBuiltinAndMatchingUrl() = runBlocking {
        val rawGroups = db.subscriptionGroupDao()
        val groups = ProtectedSubscriptionGroupDao(rawGroups, cipher)
        val id = groups.insert(
            SubscriptionGroup(name = "Source", subscriptionUrl = "https://source.example", isBuiltin = true),
        )
        val snapshot = groups.getById(id)!!
        val profileId = dao.insert(ProxyProfile(groupId = id, name = "Profile", protocolType = 1, beanBlob = secret))

        assertNull(groups.deleteBuiltinGroupWithProfiles(snapshot.copy(isBuiltin = false)))
        assertNull(groups.deleteBuiltinGroupWithProfiles(snapshot.copy(id = -1)))
        assertNull(groups.deleteBuiltinGroupWithProfiles(snapshot.copy(subscriptionUrl = "https://stale.example")))
        assertEquals(snapshot, groups.getById(id))
        assertEquals(1, raw.countByGroupId(id))
        assertEquals(listOf(profileId), groups.deleteBuiltinGroupWithProfiles(snapshot))
        assertNull(groups.getById(id))
        assertNull(dao.getById(profileId))
    }

    @Test fun protectedUrlCodecPreservesLegacyAndRejectsInvalidEnvelope() {
        val urls = SubscriptionUrlStorage(cipher)
        assertEquals("", urls.seal(""))
        assertEquals("https://legacy.example", urls.open("https://legacy.example"))
        val url = "https://пример.example/путь"
        val sealed = urls.seal(url)
        assertTrue(urls.isSealed(sealed))
        assertEquals(url, urls.open(sealed))
        val invalid = "ozero-url-1:" +
            android.util.Base64.encodeToString("legacy".toByteArray(), android.util.Base64.NO_WRAP)
        val failure = runCatching { urls.open(invalid) }.exceptionOrNull()
        assertTrue(failure is IllegalArgumentException)
        assertEquals("Invalid protected subscription URL", failure?.message)
    }

    @Test fun probeResultRejectsMissingAndChangedProtocolWithoutMutatingRecord() = runBlocking {
        val group = db.subscriptionGroupDao().insert(SubscriptionGroup(name = "Fixture"))
        val id = dao.insert(ProxyProfile(groupId = group, name = "Fixture", protocolType = 1, beanBlob = secret))
        val before = dao.getById(id)!!
        assertEquals(0, dao.updateProbeResultIfCurrent(-1, 1, secret, 42, "error", 5))
        assertEquals(0, dao.updateProbeResultIfCurrent(id, 2, secret, 42, "error", 5))
        assertEquals(before, dao.getById(id))
        assertEquals(1, dao.updateProbeResultIfCurrent(id, 1, secret, 42, null, 5))
        val updated = dao.getById(id)!!
        assertEquals(42, updated.latencyMs)
        assertNull(updated.probeError)
        assertEquals(5L, updated.lastProbeAt)
    }

    @Test fun oldPreferenceAndEmptyBlobsRemainReadable() = runBlocking {
        val backing = MemoryPrefs()
        backing.edit { it[SingboxProbeService.BEAN_KEY] = secret }
        val store = ProtectedSingboxPreferences(backing, cipher)
        assertTrue(store.data.first()[SingboxProbeService.BEAN_KEY]!!.contentEquals(secret))
        store.edit { it[SingboxProbeService.BEAN_KEY] = byteArrayOf() }
        assertTrue(store.data.first()[SingboxProbeService.BEAN_KEY]!!.isEmpty())
    }

    @Test fun restoreMigrationProtectsLegacyJournalWithoutChangingRollback() = runBlocking {
        val token = "fixture-token"
        val legacy = mutablePreferencesOf(
            stringPreferencesKey("restore.pending.token") to token,
            longPreferencesKey("restore.pending.old.id") to 1L,
            byteArrayPreferencesKey("restore.pending.old.bean") to secret,
            longPreferencesKey("restore.pending.new.id") to 2L,
            byteArrayPreferencesKey("restore.pending.new.bean") to byteArrayOf(2),
            SingboxProbeService.SELECTED_PROFILE_KEY to 2L,
            SingboxProbeService.BEAN_KEY to byteArrayOf(2),
        )
        val migration = ProtectedSingboxRestoreMigration(SingboxRestoreRecovery(db.restoreCommitDao()), cipher)
        assertTrue(migration.shouldMigrate(legacy))
        val migrated = migration.migrate(legacy)
        assertEquals(1L, migrated[SingboxProbeService.SELECTED_PROFILE_KEY])
        assertFalse(migrated[SingboxProbeService.BEAN_KEY]!!.contentEquals(secret))
        val backing = MemoryPrefs()
        backing.updateData { migrated }
        val recovered = ProtectedSingboxPreferences(backing, cipher).data.first()
        assertTrue(recovered[SingboxProbeService.BEAN_KEY]!!.contentEquals(secret))
    }

    @Test fun exportIsPortableAndRestoreProtectsProfilesAgain() = runBlocking {
        val groups = ProtectedSubscriptionGroupDao(db.subscriptionGroupDao(), cipher)
        val url = "https://example.invalid/path-token?key=synthetic-secret"
        val group = groups.insert(SubscriptionGroup(name = "Fixture", subscriptionUrl = url))
        val bean = TrojanBean().apply {
            serverAddress = "fixture.invalid"
            serverPort = 443
            password = "synthetic-password"
        }
        dao.insert(
            ProxyProfile(
                groupId = group, name = "Fixture", protocolType = 2, beanBlob = KryoSerializer.serialize(bean),
            ),
        )
        val prefs = ProtectedSingboxPreferences(MemoryPrefs(), cipher)
        val archive = requireNotNull(
            SingboxBackupStore(db, prefs, RuntimeEnvironment.getApplication(), dao, groups).export(),
        )
        assertTrue(archive.json.contains("synthetic-password"))
        assertEquals(url, org.json.JSONObject(archive.json).getJSONArray("groups").getJSONObject(0).getString("url"))
        val target = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(), SingboxDatabase::class.java,
        ).allowMainThreadQueries().build()
        try {
            val targetDao = ProtectedProxyProfileDao(target.proxyProfileDao(), FixtureCipher())
            val targetPrefs = ProtectedSingboxPreferences(MemoryPrefs(), FixtureCipher())
            val targetGroups = ProtectedSubscriptionGroupDao(target.subscriptionGroupDao(), cipher)
            SingboxBackupStore(target, targetPrefs, RuntimeEnvironment.getApplication(), targetDao, targetGroups)
                .restore(archive)
            val restoredGroup = targetGroups.getAll().single()
            assertEquals(url, restoredGroup.subscriptionUrl)
            assertFalse(
                target.subscriptionGroupDao().getById(restoredGroup.id)!!.subscriptionUrl.contains("synthetic-secret"),
            )
            val restored = targetDao.getAllFlow().first().single()
            assertEquals("synthetic-password", KryoSerializer.deserialize<TrojanBean>(restored.beanBlob).password)
            val stored = target.proxyProfileDao().getById(restored.id)!!.beanBlob
            assertFalse(stored.toList().windowed(secret.size).contains(secret.toList()))
        } finally {
            target.close()
        }
    }

    private class FixtureCipher : ProfileBlobCipher {
        var fail = false
        private var count = 0
        override fun encrypt(bytes: ByteArray): ByteArray {
            check(!fail)
            return byteArrayOf((++count).toByte()) + bytes.map { (it.toInt() xor 0x5a).toByte() }.toByteArray()
        }
        override fun decrypt(bytes: ByteArray): ByteArray =
            bytes.drop(1).map { (it.toInt() xor 0x5a).toByte() }.toByteArray()
    }

    private class MemoryPrefs : DataStore<Preferences> {
        private val state = MutableStateFlow(emptyPreferences())
        override val data: Flow<Preferences> = state
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
            transform(state.value).also { state.value = it }
    }
}
