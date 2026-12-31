package ru.ozero.singboxroom

import android.database.sqlite.SQLiteFullException
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.runBlocking
import java.lang.reflect.Proxy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
class SubscriptionGroupDaoTest {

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
    fun failedLocalProfileImportRollsBackBothTheGroupAndAPreviouslyInsertedRow() = runBlocking {
        val groups = db.subscriptionGroupDao()
        val profiles = db.proxyProfileDao()
        val original = groups.insert(SubscriptionGroup(name = "Existing"))
        val existing = ProxyProfile(groupId = original, name = "Keep", beanBlob = byteArrayOf(1), protocolType = 2)
        val prior = profiles.insert(existing)
        var attemptedId = 0L
        val error = runCatching {
            groups.insertWithProfiles(SubscriptionGroup(name = "New")) { id ->
                attemptedId = id
                profiles.insert(ProxyProfile(groupId = id, name = "First", beanBlob = byteArrayOf(2), protocolType = 2))
                throw SQLiteFullException("test fixture")
            }
        }.exceptionOrNull()
        assertTrue(error is SQLiteFullException)
        assertTrue(attemptedId > 0)
        assertNull(groups.getById(attemptedId))
        assertTrue(profiles.getByGroupId(attemptedId).isEmpty())
        assertEquals(listOf(prior), profiles.getIdsByGroupId(original))
    }

    @Test
    fun `should return null when group not found by id`() = runBlocking {
        val result = db.subscriptionGroupDao().getById(999L)
        assertNull(result)
    }

    @Test
    fun `should insert and retrieve subscription group by id`() = runBlocking {
        val group = SubscriptionGroup(
            name = "Test Group",
            subscriptionUrl = "https://example.com/sub",
        )
        val id = db.subscriptionGroupDao().insert(group)

        val retrieved = db.subscriptionGroupDao().getById(id)
        assertNotNull(retrieved)
        assertEquals("Test Group", retrieved!!.name)
        assertEquals("https://example.com/sub", retrieved.subscriptionUrl)
    }

    @Test
    fun `preset presentation changes only display fields in the latest builtin record`() = runBlocking {
        val dao = db.subscriptionGroupDao()
        val preset = SubscriptionGroup(
            name = "Old title",
            subscriptionUrl = "https://preset.example/sub",
            isBuiltin = true,
            autoUpdate = false,
            lastUpdated = 102L,
            lastAttemptAt = 101L,
            refreshGeneration = 7L,
            lastServerCount = 3,
            bytesUsed = 123L,
            userOrder = 8,
        )
        val presetId = dao.insert(preset)
        val manual = SubscriptionGroup(name = "My group", userOrder = 9)
        val manualId = dao.insert(manual)

        dao.updateBuiltinPresentation(presetId, preset.subscriptionUrl, "Current title", 1)
        dao.updateBuiltinPresentation(presetId, preset.subscriptionUrl, "Current title", 1)
        dao.updateBuiltinPresentation(presetId, "https://previous.example/sub", "Stale title", 0)
        dao.updateBuiltinPresentation(manualId, manual.subscriptionUrl, "Not applied", 0)
        dao.updateBuiltinPresentation(-1L, preset.subscriptionUrl, "Not inserted", 0)

        assertEquals(preset.copy(id = presetId, name = "Current title", userOrder = 1), dao.getById(presetId))
        assertEquals(manual.copy(id = manualId), dao.getById(manualId))
        assertEquals(2, dao.count())
    }

    @Test
    fun `should return empty list when no groups exist`() = runBlocking {
        val result = db.subscriptionGroupDao().getAll()
        assertTrue(result.isEmpty())
    }

    @Test
    fun `should return groups ordered by userOrder then id`() = runBlocking {
        val dao = db.subscriptionGroupDao()
        dao.insert(SubscriptionGroup(name = "B", userOrder = 2))
        dao.insert(SubscriptionGroup(name = "A", userOrder = 1))
        dao.insert(SubscriptionGroup(name = "C", userOrder = 2))

        val all = dao.getAll()
        assertEquals(3, all.size)
        assertEquals("A", all[0].name)
    }

    @Test
    fun `refresh order prioritizes groups without stored profiles without reordering the catalogue`() = runBlocking {
        val dao = db.subscriptionGroupDao()
        val cached = dao.insert(SubscriptionGroup(name = "Cached", userOrder = 0))
        val later = dao.insert(SubscriptionGroup(name = "Later", userOrder = 2))
        val first = dao.insert(SubscriptionGroup(name = "First", userOrder = 1, lastServerCount = 8))
        val tied = dao.insert(SubscriptionGroup(name = "Tied", userOrder = 1))
        db.proxyProfileDao().insert(
            ProxyProfile(groupId = cached, name = "Keep", beanBlob = byteArrayOf(1), protocolType = 2),
        )

        assertEquals(listOf(first, tied, later, cached), dao.getAllForRefresh().map { it.id })
        assertEquals(listOf(cached, first, tied, later), dao.getAll().map { it.id })
    }

    @Test
    fun `refresh order preserves all group options and refresh status`() = runBlocking {
        val dao = db.subscriptionGroupDao()
        val regular = SubscriptionGroup(id = 41, name = "Regular", userOrder = 0)
        val configured = SubscriptionGroup(
            id = 42,
            name = "Configured",
            subscriptionUrl = "https://example.invalid/sub",
            isBuiltin = true,
            autoUpdate = false,
            autoUpdateDelay = 45,
            lastUpdated = 101,
            lastAttemptAt = 102,
            refreshGeneration = 3,
            lastRefreshErrorCode = "timeout",
            lastServerCount = 4,
            bytesUsed = 50,
            bytesRemaining = 60,
            expiryDate = 103,
            userOrder = 1,
            updateWhenConnectedOnly = true,
            allowInsecureTls = true,
        )
        dao.insert(regular)
        dao.insert(configured)
        db.proxyProfileDao().insert(
            ProxyProfile(groupId = regular.id, name = "Cached", beanBlob = byteArrayOf(1), protocolType = 1),
        )

        assertEquals(listOf(configured, regular), dao.getAllForRefresh())
        assertEquals(listOf(regular, configured), dao.getAll())
    }

    @Test
    fun `should return null when url not found`() = runBlocking {
        val result = db.subscriptionGroupDao().getByUrl("https://notfound.example.com")
        assertNull(result)
    }

    @Test
    fun `should find group by subscription url`() = runBlocking {
        val dao = db.subscriptionGroupDao()
        dao.insert(SubscriptionGroup(name = "Sub1", subscriptionUrl = "https://sub.example.com"))

        val found = dao.getByUrl("https://sub.example.com")
        assertNotNull(found)
        assertEquals("Sub1", found!!.name)
    }

    @Test
    fun `should return only builtin groups`() = runBlocking {
        val dao = db.subscriptionGroupDao()
        dao.insert(SubscriptionGroup(name = "User Group", isBuiltin = false))
        dao.insert(SubscriptionGroup(name = "Preset 1", isBuiltin = true))
        dao.insert(SubscriptionGroup(name = "Preset 2", isBuiltin = true))

        val builtins = dao.getBuiltins()
        assertEquals(2, builtins.size)
        assertTrue(builtins.all { it.isBuiltin })
    }

    @Test
    fun `should update group name`() = runBlocking {
        val dao = db.subscriptionGroupDao()
        val id = dao.insert(SubscriptionGroup(name = "Old Name"))
        val group = dao.getById(id)!!

        dao.update(group.copy(name = "New Name"))

        assertEquals("New Name", dao.getById(id)!!.name)
    }

    @Test
    fun `should delete group`() = runBlocking {
        val dao = db.subscriptionGroupDao()
        val id = dao.insert(SubscriptionGroup(name = "To Delete"))
        dao.delete(dao.getById(id)!!)

        assertNull(dao.getById(id))
    }

    @Test
    fun `should count groups correctly`() = runBlocking {
        val dao = db.subscriptionGroupDao()
        assertEquals(0, dao.count())
        dao.insert(SubscriptionGroup(name = "G1"))
        dao.insert(SubscriptionGroup(name = "G2"))
        assertEquals(2, dao.count())
    }

    @Test
    fun `should allow multiple groups with same url for seeder idempotency via getByUrl check`() =
        runBlocking {
            val dao = db.subscriptionGroupDao()
            dao.insert(SubscriptionGroup(name = "A", subscriptionUrl = "https://shared.example.com"))
            dao.insert(SubscriptionGroup(name = "B", subscriptionUrl = "https://shared.example.com"))
            assertEquals(2, dao.count())
        }

    @Test
    fun `should preserve default field values after insert`() = runBlocking {
        val dao = db.subscriptionGroupDao()
        val id = dao.insert(SubscriptionGroup(name = "Defaults"))

        val g = dao.getById(id)!!
        assertEquals("", g.subscriptionUrl)
        assertEquals(false, g.isBuiltin)
        assertEquals(true, g.autoUpdate)
        assertEquals(360, g.autoUpdateDelay)
        assertEquals(0L, g.lastUpdated)
        assertEquals(0L, g.lastAttemptAt)
        assertNull(g.lastRefreshErrorCode)
        assertEquals(0, g.lastServerCount)
        assertEquals(0, g.userOrder)
    }

    @Test
    fun `should persist subscription refresh status`() = runBlocking {
        val dao = db.subscriptionGroupDao()
        val id = dao.insert(
            SubscriptionGroup(
                name = "Status",
                lastUpdated = 100L,
                lastAttemptAt = 200L,
                lastRefreshErrorCode = "timeout",
                lastServerCount = 7,
            ),
        )

        val group = dao.getById(id)!!
        assertEquals(100L, group.lastUpdated)
        assertEquals(200L, group.lastAttemptAt)
        assertEquals("timeout", group.lastRefreshErrorCode)
        assertEquals(7, group.lastServerCount)
    }

    @Test
    fun `migration disables auto update only for builtin groups`() {
        val statements = mutableListOf<String>()
        val database = Proxy.newProxyInstance(
            SupportSQLiteDatabase::class.java.classLoader,
            arrayOf(SupportSQLiteDatabase::class.java),
        ) { _, method, args ->
            if (method.name == "execSQL") statements += args?.first() as String
            null
        } as SupportSQLiteDatabase

        SingboxDatabase.MIGRATION_2_3.migrate(database)

        assertTrue(
            statements.contains(
                "UPDATE `subscription_groups` SET `autoUpdate` = 0 WHERE `isBuiltin` = 1",
            ),
        )
    }

    @Test
    fun `migration adds refresh status and enables remote auto update`() {
        val statements = mutableListOf<String>()
        val database = Proxy.newProxyInstance(
            SupportSQLiteDatabase::class.java.classLoader,
            arrayOf(SupportSQLiteDatabase::class.java),
        ) { _, method, args ->
            if (method.name == "execSQL") statements += args?.first() as String
            null
        } as SupportSQLiteDatabase

        SingboxDatabase.MIGRATION_3_4.migrate(database)

        assertTrue(statements.any { it.contains("ADD COLUMN `lastAttemptAt`") })
        assertTrue(statements.any { it.contains("ADD COLUMN `lastRefreshErrorCode`") })
        assertTrue(statements.any { it.contains("ADD COLUMN `lastServerCount`") })
        assertTrue(
            statements.any {
                it.contains("SET `autoUpdate` = 1") && it.contains("WHERE `subscriptionUrl` != ''")
            },
        )
    }

    @Test
    fun `migration adds refresh generation with a stable default`() {
        val statements = mutableListOf<String>()
        val database = Proxy.newProxyInstance(
            SupportSQLiteDatabase::class.java.classLoader,
            arrayOf(SupportSQLiteDatabase::class.java),
        ) { _, method, args ->
            if (method.name == "execSQL") statements += args?.first() as String
            null
        } as SupportSQLiteDatabase

        SingboxDatabase.MIGRATION_5_6.migrate(database)

        assertEquals(
            "ALTER TABLE `subscription_groups` ADD COLUMN `refreshGeneration` INTEGER NOT NULL DEFAULT 0",
            statements.single(),
        )
    }

    @Test
    fun `refresh commit is conditional on persistent generation`() = runBlocking {
        val id = db.subscriptionGroupDao().insert(SubscriptionGroup(name = "Remote"))
        val dao = db.subscriptionGroupDao()

        assertEquals(1, dao.tryBeginRefresh(id, expectedGeneration = 0L, attemptAt = 10L))
        assertEquals(0, dao.tryBeginRefresh(id, expectedGeneration = 0L, attemptAt = 20L))
        assertEquals(
            0,
            dao.commitRefresh(
                id = id,
                refreshGeneration = 0L,
                lastUpdated = 30L,
                lastAttemptAt = 10L,
                lastRefreshErrorCode = null,
                lastServerCount = 1,
                bytesUsed = 0L,
                bytesRemaining = 0L,
                expiryDate = 0L,
            ),
        )
        assertEquals(
            1,
            dao.commitRefresh(
                id = id,
                refreshGeneration = 1L,
                lastUpdated = 30L,
                lastAttemptAt = 10L,
                lastRefreshErrorCode = null,
                lastServerCount = 1,
                bytesUsed = 0L,
                bytesRemaining = 0L,
                expiryDate = 0L,
            ),
        )
    }
}
