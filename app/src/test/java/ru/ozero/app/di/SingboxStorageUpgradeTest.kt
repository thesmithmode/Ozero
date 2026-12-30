package ru.ozero.app.di

import android.app.Application
import androidx.datastore.preferences.core.byteArrayPreferencesKey
import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.room.Room
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import ru.ozero.singboxroom.SingboxDatabase
import ru.ozero.singboxroom.entity.ProxyProfile
import ru.ozero.singboxroom.entity.SubscriptionGroup
import ru.ozero.singboxroom.dao.SubscriptionGroupDao
import ru.ozero.singboxsubscription.GroupSeeder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class SingboxStorageUpgradeTest {
    private val db = Room.inMemoryDatabaseBuilder(
        RuntimeEnvironment.getApplication(), SingboxDatabase::class.java,
    ).allowMainThreadQueries().build()
    private val cipher = TestCipher()
    private val rawGroups = db.subscriptionGroupDao()
    private val rawProfiles = db.proxyProfileDao()
    private val groups = ProtectedSubscriptionGroupDao(rawGroups, cipher)
    private val url = "https://example.invalid/private-token?key=synthetic-secret"
    private val blob = "synthetic-password".toByteArray()

    @After fun close() = db.close()

    @Test fun explicitManualSubscriptionsMayShareAnExistingUrl() = runBlocking {
        val source = "https://example.invalid/shared"
        val first = groups.insert(SubscriptionGroup(name = "first", subscriptionUrl = source))
        val second = groups.insert(SubscriptionGroup(name = "second", subscriptionUrl = source))
        assertTrue(first != second)
        assertEquals(2, groups.getAll().count { it.subscriptionUrl == source })
    }

    @Test fun explicitManualImportAfterMigrationStillAddsAnotherGroup() = runBlocking {
        val old = "https://old.example/sub"
        val current = "https://new.example/sub"
        val id = groups.insert(SubscriptionGroup(name = "builtin", subscriptionUrl = old, isBuiltin = true))
        assertEquals(1, groups.migrateBuiltinUrl(id, old, current, 0))
        val manual = groups.insert(SubscriptionGroup(name = "manual", subscriptionUrl = current))
        assertTrue(manual != id)
        assertEquals(2, groups.getAll().count { it.subscriptionUrl == current })
        assertFalse(groups.getById(manual)!!.isBuiltin)
    }

    @Test fun concurrentManualImportPreventsProtectedInitialSeed() = runBlocking {
        val source = "https://example.invalid/new"
        val racing = object : SubscriptionGroupDao by groups {
            override suspend fun insertBuiltinIfAbsent(group: SubscriptionGroup): Long? {
                groups.insert(SubscriptionGroup(name = "manual", subscriptionUrl = source))
                return groups.insertBuiltinIfAbsent(group)
            }
        }
        GroupSeeder(racing).seedPresetsAutomatically(listOf(GroupSeeder.PresetGroup("builtin", source)))
        val stored = groups.getAll().filter { it.subscriptionUrl == source }
        assertEquals(1, stored.size)
        assertFalse(stored.single().isBuiltin)
        assertEquals("manual", stored.single().name)
    }

    @Test fun concurrentManualImportPreventsProtectedMirrorMigration() = runBlocking {
        val old = "https://old.example/sub"
        val current = "https://new.example/sub"
        val builtin = groups.insert(SubscriptionGroup(name = "builtin", subscriptionUrl = old, isBuiltin = true))
        val racing = object : SubscriptionGroupDao by groups {
            override suspend fun migrateBuiltinUrl(id: Long, oldUrl: String, newUrl: String, generation: Long): Int {
                groups.insert(SubscriptionGroup(name = "manual", subscriptionUrl = current))
                return groups.migrateBuiltinUrl(id, oldUrl, newUrl, generation)
            }
        }
        GroupSeeder(racing).seedPresetsAutomatically(
            listOf(GroupSeeder.PresetGroup("builtin", current, "singbox", "one", listOf(old))),
        )
        assertEquals(old, groups.getById(builtin)!!.subscriptionUrl)
        assertEquals(1, groups.getAll().count { it.subscriptionUrl == current })
        assertFalse(groups.getByUrl(current)!!.isBuiltin)
    }

    @Test fun urlWritesAreProtectedAndLookupUsesOriginalUrl() = runBlocking {
        val id = groups.insert(SubscriptionGroup(name = "private", subscriptionUrl = url))
        val stored = rawGroups.getById(id)!!.subscriptionUrl
        assertFalse(stored.contains("private-token"))
        assertFalse(stored.contains("synthetic-secret"))
        assertEquals(url, groups.getById(id)!!.subscriptionUrl)
        assertEquals(id, groups.getByUrl(url)!!.id)
        assertEquals(url, groups.getAllFlow().first().single().subscriptionUrl)
        groups.update(groups.getById(id)!!.copy(name = "changed"))
        assertEquals(id, groups.getByUrl(url)!!.id)
    }

    @Test fun publicCatalogAndTransactionalInsertKeepWorking() = runBlocking {
        val publicUrl = "https://example.invalid/public"
        var insertedId = 0L
        groups.insertWithProfiles(SubscriptionGroup(name = "public", subscriptionUrl = publicUrl, isBuiltin = true)) {
            insertedId = it
            ProtectedProxyProfileDao(rawProfiles, cipher).insert(
                ProxyProfile(groupId = it, name = "profile", protocolType = 1, beanBlob = blob),
            )
        }
        assertEquals(insertedId, groups.getByUrl(publicUrl)!!.id)
        assertEquals(publicUrl, groups.getBuiltins().single().subscriptionUrl)
        assertEquals(publicUrl, groups.getAllForRefresh().single().subscriptionUrl)
        assertEquals(1, rawProfiles.countByGroupId(insertedId))
    }

    @Test fun migrationProtectsLegacyAndPreservesExistingCiphertextAndPublicGroups() = runBlocking {
        val legacy = rawGroups.insert(SubscriptionGroup(name = "legacy", subscriptionUrl = url))
        val public = rawGroups.insert(
            SubscriptionGroup(name = "public", subscriptionUrl = "https://example.invalid/list", isBuiltin = true),
        )
        val profile = rawProfiles.insert(
            ProxyProfile(groupId = legacy, name = "legacy", protocolType = 1, beanBlob = blob),
        )
        val protectedId = ProtectedProxyProfileDao(rawProfiles, cipher).insert(
            ProxyProfile(groupId = legacy, name = "protected", protocolType = 1, beanBlob = blob),
        )
        val protectedBefore = rawProfiles.getById(protectedId)!!.beanBlob
        upgradeSingboxStorage(db.openHelper.writableDatabase, cipher)
        assertFalse(rawGroups.getById(legacy)!!.subscriptionUrl.contains("synthetic-secret"))
        assertEquals(url, groups.getByUrl(url)!!.subscriptionUrl)
        assertEquals("https://example.invalid/list", groups.getById(public)!!.subscriptionUrl)
        assertFalse(rawProfiles.getById(profile)!!.beanBlob.contentEquals(blob))
        assertArrayEquals(blob, ProtectedProxyProfileDao(rawProfiles, cipher).getById(profile)!!.beanBlob)
        assertArrayEquals(protectedBefore, rawProfiles.getById(protectedId)!!.beanBlob)
        upgradeSingboxStorage(db.openHelper.writableDatabase, cipher)
        assertArrayEquals(protectedBefore, rawProfiles.getById(protectedId)!!.beanBlob)
    }

    @Test fun openingExistingDatabaseCompletesUpgradeBeforeFirstRead() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val name = "singbox-upgrade-test.db"
        context.deleteDatabase(name)
        val old = Room.databaseBuilder(context, SingboxDatabase::class.java, name)
            .allowMainThreadQueries().build()
        val id = old.subscriptionGroupDao().insert(SubscriptionGroup(name = "legacy", subscriptionUrl = url))
        old.proxyProfileDao().insert(ProxyProfile(groupId = id, name = "legacy", protocolType = 1, beanBlob = blob))
        old.close()
        val upgraded = Room.databaseBuilder(context, SingboxDatabase::class.java, name)
            .allowMainThreadQueries().addCallback(SingboxStorageUpgradeCallback(cipher)).build()
        try {
            assertFalse(upgraded.subscriptionGroupDao().getById(id)!!.subscriptionUrl.contains("synthetic-secret"))
            assertFalse(upgraded.proxyProfileDao().getByGroupId(id).single().beanBlob.contentEquals(blob))
            assertEquals(
                url,
                ProtectedSubscriptionGroupDao(upgraded.subscriptionGroupDao(), cipher).getById(id)!!.subscriptionUrl,
            )
        } finally {
            upgraded.close()
            context.deleteDatabase(name)
        }
    }

    @Test fun failedUpgradeRollsBackEveryRow() = runBlocking {
        val id = rawGroups.insert(SubscriptionGroup(name = "legacy", subscriptionUrl = url))
        val profile = rawProfiles.insert(ProxyProfile(groupId = id, name = "legacy", protocolType = 1, beanBlob = blob))
        cipher.failAfter = 1
        try {
            upgradeSingboxStorage(db.openHelper.writableDatabase, cipher)
            fail("upgrade must fail")
        } catch (_: IllegalStateException) { }
        assertEquals(url, rawGroups.getById(id)!!.subscriptionUrl)
        assertArrayEquals(blob, rawProfiles.getById(profile)!!.beanBlob)
        cipher.failAfter = Int.MAX_VALUE
        upgradeSingboxStorage(db.openHelper.writableDatabase, cipher)
        assertEquals(url, groups.getById(id)!!.subscriptionUrl)
        assertArrayEquals(blob, ProtectedProxyProfileDao(rawProfiles, cipher).getById(profile)!!.beanBlob)
    }

    @Test fun concurrentUpdateIsNotOverwrittenByUpgrade() = runBlocking {
        val id = rawGroups.insert(SubscriptionGroup(name = "legacy", subscriptionUrl = url))
        val freshUrl = "https://example.invalid/new-path?key=new-secret"
        val freshStored = SubscriptionUrlStorage(cipher).seal(freshUrl)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val blockingCipher = object : ProfileBlobCipher {
            override fun encrypt(bytes: ByteArray): ByteArray {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                return cipher.encrypt(bytes)
            }
            override fun decrypt(bytes: ByteArray): ByteArray = cipher.decrypt(bytes)
        }
        val upgrade = async(Dispatchers.IO) { upgradeSingboxStorage(db.openHelper.writableDatabase, blockingCipher) }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val writerStarted = CountDownLatch(1)
            val update = async(Dispatchers.IO) {
                writerStarted.countDown()
                rawGroups.update(SubscriptionGroup(id = id, name = "fresh", subscriptionUrl = freshStored))
            }
            assertTrue(writerStarted.await(5, TimeUnit.SECONDS))
            release.countDown()
            upgrade.await()
            update.await()
            assertEquals(freshUrl, groups.getById(id)!!.subscriptionUrl)
            assertEquals("fresh", groups.getById(id)!!.name)
        } finally {
            release.countDown()
        }
    }

    @Test fun preferenceMigrationProtectsOldValuesAndKeepsExistingCiphertext() = runBlocking {
        val active = byteArrayPreferencesKey("singbox_vless_bean")
        val journal = byteArrayPreferencesKey("restore.pending.old.bean")
        val protected = ProfileBlobStorage(cipher).seal(blob)
        val current = mutablePreferencesOf(active to protected, journal to blob)
        val migration = ProtectedSingboxLegacyMigration(cipher)
        assertTrue(migration.shouldMigrate(current))
        val result = migration.migrate(current)
        assertArrayEquals(protected, result[active])
        assertArrayEquals(protected, result[journal])
        assertFalse(migration.shouldMigrate(result))
    }

    @Test fun preferenceMigrationFailureLeavesInputUnchanged() = runBlocking {
        val key = byteArrayPreferencesKey("singbox_vless_bean")
        val original = mutablePreferencesOf(key to blob)
        cipher.failAfter = 0
        val migration = ProtectedSingboxLegacyMigration(cipher)
        try {
            migration.migrate(original)
            fail("migration must fail")
        } catch (_: IllegalStateException) { }
        assertArrayEquals(blob, original[key])
    }

    private class TestCipher : ProfileBlobCipher {
        var failAfter = Int.MAX_VALUE
        private var count = 0
        override fun encrypt(bytes: ByteArray): ByteArray {
            check(count++ < failAfter)
            return byteArrayOf(count.toByte()) + bytes.map { (it.toInt() xor 0x5a).toByte() }.toByteArray()
        }
        override fun decrypt(bytes: ByteArray): ByteArray =
            bytes.drop(1).map { (it.toInt() xor 0x5a).toByte() }.toByteArray()
    }
}
