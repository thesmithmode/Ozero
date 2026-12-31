package ru.ozero.singboxsubscription

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.jupiter.api.Test
import ru.ozero.singboxfmt.BuiltinSubscriptionPolicy
import ru.ozero.singboxroom.dao.SubscriptionGroupDao
import ru.ozero.singboxroom.entity.SubscriptionGroup
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class GroupSeederHistoryTest {
    private val first = GroupSeeder.PresetGroup("First", "https://first.example/sub")
    private val second = GroupSeeder.PresetGroup("Second", "https://second.example/sub")
    private val dao = FakeSubscriptionGroupDao()
    private val history = RecordingHistory()
    private val seeder = GroupSeeder(dao, history)

    @Test
    fun `delete requested with old builtin URL removes migrated group and records identity`() = runBlocking {
        val old = "https://old.example/sub"
        val current = "https://new.example/sub"
        val stable = "builtin:singbox:one"
        val saved = mutableSetOf<String>()
        val records = object : PresetSeedHistory {
            override fun keyFor(url: String): String? = stable.takeIf { url == old || url == current }
            override suspend fun keys(): Set<String> = saved.toSet()
            override suspend fun remember(key: String) {
                saved += key
            }
        }
        val id = dao.insert(SubscriptionGroup(name = "builtin", subscriptionUrl = old, isBuiltin = true))
        val stale = requireNotNull(dao.getById(id))
        val seeder = GroupSeeder(dao, records)
        seeder.seedPresetsAutomatically(
            listOf(GroupSeeder.PresetGroup("builtin", current, "singbox", "one", listOf(old))),
        )
        var cleaned = false
        seeder.deleteGroup(stale) { cleaned = true }
        assertTrue(cleaned)
        assertEquals(null, dao.getById(id))
        assertEquals(setOf(stable), saved)
    }

    @Test
    fun `stale manual or different identity is not deleted`() = runBlocking {
        val records = object : PresetSeedHistory {
            override fun keyFor(url: String): String? = mapOf("old" to "builtin:a:one", "other" to "builtin:a:two")[url]
            override suspend fun keys(): Set<String> = emptySet()
            override suspend fun remember(key: String) = Unit
        }
        val id = dao.insert(SubscriptionGroup(name = "item", subscriptionUrl = "other", isBuiltin = true))
        val seeder = GroupSeeder(dao, records)
        seeder.deleteGroup(SubscriptionGroup(id = id, name = "item", subscriptionUrl = "old", isBuiltin = true)) {
            error("deleted different identity")
        }
        dao.update(requireNotNull(dao.getById(id)).copy(isBuiltin = false))
        seeder.deleteGroup(SubscriptionGroup(id = id, name = "item", subscriptionUrl = "old", isBuiltin = false)) {
            error("deleted manual group")
        }
        assertEquals("other", dao.getById(id)?.subscriptionUrl)
    }

    @Test
    fun `mirror update retains builtin id profiles and settings and never changes manual group`() = runBlocking {
        val old = "https://old.example/sub"
        val current = "https://new.example/sub"
        val manualId = dao.insert(SubscriptionGroup(name = "Same", subscriptionUrl = "https://manual.example/sub"))
        val builtinId = dao.insert(
            SubscriptionGroup(name = "Old", subscriptionUrl = old, isBuiltin = true, autoUpdate = false),
        )
        dao.profileGroupIds.add(builtinId)
        val preset = GroupSeeder.PresetGroup("Same", current, "singbox", "one", listOf(old))
        val beforeManual = dao.getById(manualId)
        GroupSeeder(dao).seedPresetsAutomatically(listOf(preset))
        assertEquals(beforeManual, dao.getById(manualId))
        assertEquals(current, dao.getById(builtinId)?.subscriptionUrl)
        assertEquals(false, dao.getById(builtinId)?.autoUpdate)
        assertEquals(listOf(builtinId), dao.profileGroupIds)
    }

    @Test
    fun `automatic startup respects migrated identity and leaves manual names unchanged`() = runBlocking {
        val stable = "builtin:singbox:first"
        val records = object : PresetSeedHistory {
            override fun keyFor(url: String): String? = stable.takeIf { url == first.url }
            override suspend fun keys(): Set<String> = setOf(stable)
            override suspend fun remember(key: String) = Unit
        }
        val manual = SubscriptionGroup(name = first.name, subscriptionUrl = "https://manual.example/sub")
        dao.insert(manual)
        val before = dao.groups.toList()
        GroupSeeder(dao, records).seedPresetsAutomatically(listOf(first))
        assertEquals(before, dao.groups)
    }

    @Test
    fun `automatic first startup creates every catalog group in order`() = runBlocking {
        val presets = List(9) { index ->
            GroupSeeder.PresetGroup("Preset $index", "https://source$index.example/sub")
        }

        seeder.seedPresetsAutomatically(presets)

        assertEquals(presets.map { it.name }, dao.groups.map { it.name })
        assertEquals(presets.map { it.url }, dao.groups.map { it.subscriptionUrl })
        assertEquals(presets.indices.toList(), dao.groups.map { it.userOrder })
        assertTrue(dao.groups.all { it.isBuiltin && it.autoUpdate && it.autoUpdateDelay == 360 })
        assertEquals(9, history.writes)
    }

    @Test
    fun `automatic startup preserves deletion and adds a newly introduced preset`() = runBlocking {
        seeder.seedPresetsAutomatically(listOf(first))
        dao.delete(dao.groups.single())
        seeder.seedPresetsAutomatically(listOf(first, second))
        assertEquals(listOf(second.url), dao.groups.map { it.subscriptionUrl })
    }

    @Test
    fun `manual restore adds a deleted preset despite its history`() = runBlocking {
        seeder.seedPresetsAutomatically(listOf(first))
        dao.delete(dao.groups.single())
        seeder.seedPresets(listOf(first))
        assertEquals(listOf(first.url), dao.groups.map { it.subscriptionUrl })
    }

    @Test
    fun `existing preset is remembered so its later deletion survives startup`() = runBlocking {
        dao.insert(ru.ozero.singboxroom.entity.SubscriptionGroup(name = first.name, subscriptionUrl = first.url))
        seeder.seedPresetsAutomatically(listOf(first))
        dao.delete(dao.groups.single())
        GroupSeeder(dao, history).seedPresetsAutomatically(listOf(first))
        assertTrue(dao.groups.isEmpty())
    }

    @Test
    fun `repeated startup does not write already recorded presets`() = runBlocking {
        seeder.seedPresetsAutomatically(listOf(first, second))
        assertEquals(2, history.writes)
        GroupSeeder(dao, history).seedPresetsAutomatically(listOf(first, second))
        assertEquals(2, history.writes)
    }

    @Test
    fun `simultaneous startup and restore do not duplicate presets`() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var firstInsert = true
        val delayed = object : ru.ozero.singboxroom.dao.SubscriptionGroupDao by dao {
            override suspend fun insertBuiltinIfAbsent(group: ru.ozero.singboxroom.entity.SubscriptionGroup): Long? {
                if (firstInsert) {
                    firstInsert = false
                    entered.complete(Unit)
                    release.await()
                }
                return dao.insertBuiltinIfAbsent(group)
            }
        }
        val concurrentSeeder = GroupSeeder(delayed, history)
        val startup = async { concurrentSeeder.seedPresetsAutomatically(listOf(first, second)) }
        entered.await()
        val restore = async { concurrentSeeder.seedPresets(listOf(first, second)) }
        yield()
        release.complete(Unit)
        listOf(
            startup,
            restore,
        ).awaitAll()
        assertEquals(listOf(first.url, second.url), dao.groups.map { it.subscriptionUrl })
    }

    @Test
    fun `failed insertion does not record a preset and startup retries it`() = runBlocking {
        val failing = object : ru.ozero.singboxroom.dao.SubscriptionGroupDao by dao {
            override suspend fun insertBuiltinIfAbsent(group: ru.ozero.singboxroom.entity.SubscriptionGroup): Long? =
                error("insert failed")
        }
        assertFailsWith<IllegalStateException> {
            GroupSeeder(failing, history).seedPresetsAutomatically(listOf(first))
        }
        assertTrue(history.keys().isEmpty())
        seeder.seedPresetsAutomatically(listOf(first))
        assertEquals(listOf(first.url), dao.groups.map { it.subscriptionUrl })
    }

    @Test
    fun `existing group after interrupted history write is not duplicated on retry`() = runBlocking {
        history.failWrite = true
        assertFailsWith<IllegalStateException> { seeder.seedPresetsAutomatically(listOf(first)) }
        history.failWrite = false
        seeder.seedPresetsAutomatically(listOf(first))
        assertEquals(listOf(first.url), dao.groups.map { it.subscriptionUrl })
        assertEquals(1, history.keys().size)
    }

    @Test
    fun `deletion after interrupted recording survives restart and allows explicit restore`() = runBlocking {
        history.failWrite = true
        assertFailsWith<IllegalStateException> { seeder.seedPresetsAutomatically(listOf(first)) }
        val group = dao.groups.single()
        var cleaned = false
        assertFailsWith<IllegalStateException> { seeder.deleteGroup(group) { cleaned = true } }
        assertFalse(cleaned)
        assertEquals(group, dao.groups.single())
        history.failWrite = false
        seeder.deleteGroup(group) { cleaned = true }
        assertTrue(cleaned)
        val restarted = GroupSeeder(dao, history)
        restarted.seedPresetsAutomatically(listOf(first))
        assertTrue(dao.groups.isEmpty())
        restarted.seedPresets(listOf(first))
        assertEquals(first.url, dao.groups.single().subscriptionUrl)
    }

    @Test
    fun `startup with an old history snapshot cannot reinsert a concurrently deleted preset`() = runBlocking {
        val group = SubscriptionGroup(id = 1, name = first.name, subscriptionUrl = first.url, isBuiltin = true)
        val manual = SubscriptionGroup(id = 2, name = first.name, subscriptionUrl = "https://manual.example/sub")
        dao.insert(group)
        dao.insert(manual)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val delayed = object : SubscriptionGroupDao by dao {
            override suspend fun getByUrl(url: String): SubscriptionGroup? {
                entered.complete(Unit)
                release.await()
                return dao.getByUrl(url)
            }
        }
        val concurrent = GroupSeeder(delayed, history)
        val startup = async { concurrent.seedPresetsAutomatically(listOf(first)) }
        withTimeout(5_000) { entered.await() }
        val deletion = async(start = CoroutineStart.UNDISPATCHED) { concurrent.deleteGroup(group) {} }
        val unrelated = async(start = CoroutineStart.UNDISPATCHED) { concurrent.deleteGroup(manual) {} }
        try {
            assertFalse(deletion.isCompleted)
            assertTrue(unrelated.isCompleted)
            assertTrue(history.keys().isEmpty())
        } finally {
            release.complete(Unit)
        }
        withTimeout(5_000) { awaitAll(startup, deletion, unrelated) }
        GroupSeeder(dao, history).seedPresetsAutomatically(listOf(first))
        assertTrue(dao.groups.isEmpty())
    }

    private inner class RecordingHistory : PresetSeedHistory {
        private val recorded = mutableSetOf<String>()
        var failWrite = false
        var writes = 0

        override fun keyFor(url: String): String? = BuiltinSubscriptionPolicy.key(url, listOf(first.url, second.url))

        override suspend fun keys(): Set<String> = recorded.toSet()

        override suspend fun remember(key: String) {
            check(!failWrite)
            writes++
            recorded += key
        }
    }
}
