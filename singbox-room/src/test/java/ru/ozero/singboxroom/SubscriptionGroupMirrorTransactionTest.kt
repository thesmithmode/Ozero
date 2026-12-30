package ru.ozero.singboxroom

import androidx.room.Room
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import ru.ozero.singboxroom.entity.ProxyProfile
import ru.ozero.singboxroom.entity.SubscriptionGroup

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SubscriptionGroupMirrorTransactionTest {
    private lateinit var db: SingboxDatabase

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(),
            SingboxDatabase::class.java,
        ).allowMainThreadQueries().build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `mirror migration preserves groups and profiles and rejects stale or occupied destinations`() = runBlocking {
        val groups = db.subscriptionGroupDao()
        val profiles = db.proxyProfileDao()
        val oldUrl = "https://old.example.invalid/sub"
        val newUrl = "https://new.example.invalid/sub"
        val builtin = SubscriptionGroup(
            id = 101, name = "Custom name", subscriptionUrl = oldUrl, isBuiltin = true,
            autoUpdate = false, autoUpdateDelay = 45, refreshGeneration = 7, lastUpdated = 123,
            lastAttemptAt = 124, lastRefreshErrorCode = "timeout", lastServerCount = 1,
            bytesUsed = 20, bytesRemaining = 30, expiryDate = 456, userOrder = 3,
            updateWhenConnectedOnly = true, allowInsecureTls = true,
        )
        val user = SubscriptionGroup(id = 102, name = "User", subscriptionUrl = newUrl, autoUpdate = false)
        val profile = ProxyProfile(
            id = 201, groupId = builtin.id, name = "Saved", beanBlob = byteArrayOf(1, 2),
            protocolType = 2, userOrder = 4, latencyMs = 50,
        )
        assertEquals(builtin.id, groups.insertBuiltinIfAbsent(builtin))
        groups.insert(user)
        profiles.insert(profile)

        assertNull(
            groups.insertBuiltinIfAbsent(
                SubscriptionGroup(name = "Duplicate", subscriptionUrl = newUrl, isBuiltin = true),
            ),
        )
        assertEquals(0, groups.migrateBuiltinUrl(builtin.id, oldUrl, newUrl, 7))
        assertEquals(0, groups.migrateBuiltinUrl(user.id, newUrl, oldUrl, 0))
        assertEquals(builtin, groups.getById(builtin.id))
        assertEquals(user, groups.getById(user.id))
        assertEquals(listOf(profile), profiles.getByGroupId(builtin.id))

        groups.delete(user)
        assertEquals(0, groups.migrateBuiltinUrl(builtin.id, oldUrl, newUrl, 6))
        assertEquals(0, groups.migrateBuiltinUrl(builtin.id, newUrl, oldUrl, 7))
        assertEquals(0, groups.migrateBuiltinUrl(999, oldUrl, newUrl, 7))
        assertEquals(builtin, groups.getById(builtin.id))
        assertEquals(1, groups.migrateBuiltinUrl(builtin.id, oldUrl, newUrl, 7))
        assertEquals(builtin.copy(subscriptionUrl = newUrl, refreshGeneration = 8), groups.getById(builtin.id))
        assertEquals(listOf(profile), profiles.getByGroupId(builtin.id))
        assertNull(groups.getByUrl(oldUrl))
        assertEquals(0, groups.migrateBuiltinUrl(builtin.id, oldUrl, newUrl, 7))
        assertEquals(builtin.copy(subscriptionUrl = newUrl, refreshGeneration = 8), groups.getByUrl(newUrl))
    }
}
