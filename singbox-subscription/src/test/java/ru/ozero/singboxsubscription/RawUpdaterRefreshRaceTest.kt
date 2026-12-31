package ru.ozero.singboxsubscription

import androidx.room.withTransaction
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Test
import ru.ozero.singboxroom.SingboxDatabase
import ru.ozero.singboxroom.dao.ProxyProfileDao
import ru.ozero.singboxroom.dao.SubscriptionGroupDao
import ru.ozero.singboxroom.entity.ProxyProfile
import ru.ozero.singboxroom.entity.SubscriptionGroup
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class RawUpdaterRefreshRaceTest {
    private val group = SubscriptionGroup(id = 1, name = "Remote", subscriptionUrl = "https://remote.example/sub")
    private val groups = FakeSubscriptionGroupDao().apply { groups.add(group) }
    private val profiles = FakeProxyProfileDao()
    private val link = "vless://aaaaaaaa-1111-1111-1111-aaaaaaaaaaaa@node.example:443?type=tcp&security=none#Node"

    private fun response() = Response.Builder()
        .request(Request.Builder().url(group.subscriptionUrl).build())
        .protocol(Protocol.HTTP_1_1)
        .code(200)
        .message("OK")
        .body(link.toResponseBody())
        .build()

    private fun client(onEnqueue: (Call, Callback) -> Unit): OkHttpClient {
        val call = mockk<Call>(relaxed = true)
        every { call.enqueue(any()) } answers { onEnqueue(call, firstArg()) }
        val client = mockk<OkHttpClient>()
        every { client.newCall(any()) } returns call
        return client
    }

    @Test
    fun `overlapping automatic refreshes share the failure cooldown but manual retry still downloads`() = runBlocking {
        val pending = CompletableDeferred<Pair<Call, Callback>>()
        val transport = client { call, callback ->
            if (!pending.complete(call to callback)) callback.onResponse(call, response())
        }
        val updater = RawUpdater(transport, groups, profiles)
        val first = async { updater.refreshIfDue(group) }
        val (call, callback) = withTimeout(5_000) { pending.await() }
        val second = async(start = CoroutineStart.UNDISPATCHED) { updater.refreshIfDue(group) }
        callback.onFailure(call, IOException("offline"))

        assertTrue(first.await().isFailure)
        assertEquals(0, second.await().getOrThrow())
        val failed = groups.groups.single()
        assertEquals(1L, failed.refreshGeneration)
        assertTrue(failed.lastAttemptAt > 0)
        assertTrue(profiles.profiles.isEmpty())
        assertEquals(1, updater.refresh(group).getOrThrow())
        assertEquals(2L, groups.groups.single().refreshGeneration)
        assertNull(groups.groups.single().lastRefreshErrorCode)
    }

    @Test
    fun `scheduled refresh respects edits and successful updates made since the worker snapshot`() = runBlocking {
        val updater = RawUpdater(client { _, _ -> error("unexpected download") }, groups, profiles)
        val now = System.currentTimeMillis()
        val changes = listOf(
            group.copy(autoUpdate = false),
            group.copy(subscriptionUrl = ""),
            group.copy(lastUpdated = now, lastAttemptAt = now - 60 * 60_000L),
        )
        for (current in changes) {
            groups.update(current)
            assertEquals(0, updater.refreshIfDue(group).getOrThrow())
            assertEquals(current, groups.groups.single())
        }
    }

    @Test
    fun `scheduled refresh uses the current source URL after an edit`() = runBlocking {
        val edited = group.copy(subscriptionUrl = "https://updated.example/list")
        groups.update(edited)
        val transport = client { call, callback -> callback.onResponse(call, response()) }
        val updater = RawUpdater(transport, groups, profiles)

        assertEquals(1, updater.refreshIfDue(group).getOrThrow())
        verify(exactly = 1) { transport.newCall(match { it.url.toString() == edited.subscriptionUrl }) }
    }

    @Test
    fun `manual refresh uses the migrated URL rather than publishing an old feed`() = runBlocking {
        val requested = group.copy(isBuiltin = true)
        groups.update(requested)
        val migratedUrl = "https://updated.example/list"
        assertEquals(1, groups.migrateBuiltinUrl(requested.id, requested.subscriptionUrl, migratedUrl, 0L))
        val transport = client { call, callback -> callback.onResponse(call, response()) }
        val updater = RawUpdater(transport, groups, profiles)

        assertEquals(1, updater.refresh(requested).getOrThrow())
        verify(exactly = 1) { transport.newCall(match { it.url.toString() == migratedUrl }) }
        verify(exactly = 0) { transport.newCall(match { it.url.toString() == requested.subscriptionUrl }) }
        assertEquals(migratedUrl, groups.groups.single().subscriptionUrl)
        assertEquals(2L, groups.groups.single().refreshGeneration)
        assertEquals("Node", profiles.profiles.single().name)
    }

    @Test
    fun `insecure retry from a stale source does not start a download or claim a generation`() = runBlocking {
        val changedSources = listOf(
            group.copy(subscriptionUrl = "https://updated.example/list"),
            group.copy(isBuiltin = true),
            group.copy(allowInsecureTls = true),
        )
        val transport = client { _, _ -> error("unexpected download") }
        val updater = RawUpdater(transport, groups, profiles)

        for (source in changedSources) {
            val edited = source.copy(refreshGeneration = 7L)
            groups.update(edited)

            assertTrue(updater.refresh(group, allowInsecureRetry = true).isFailure)
            assertEquals(edited, groups.groups.single())
        }
        verify(exactly = 0) { transport.newCall(any()) }
        assertTrue(profiles.profiles.isEmpty())
    }

    @Test
    fun `insecure retry rechecks its source after claiming a generation`() = runBlocking {
        val changed = group.copy(allowInsecureTls = true)
        val competing = object : SubscriptionGroupDao by groups {
            override suspend fun tryBeginRefresh(id: Long, expectedGeneration: Long, attemptAt: Long): Int {
                groups.update(changed)
                return groups.tryBeginRefresh(id, expectedGeneration, attemptAt)
            }
        }
        val transport = client { _, _ -> error("unexpected download") }
        val updater = RawUpdater(transport, competing, profiles)

        assertTrue(updater.refresh(group, allowInsecureRetry = true).isFailure)
        verify(exactly = 0) { transport.newCall(any()) }
        assertTrue(profiles.profiles.isEmpty())
    }

    @Test
    fun `losing a generation race rechecks the winning attempt before requesting again`() = runBlocking {
        val competing = object : SubscriptionGroupDao by groups {
            override suspend fun tryBeginRefresh(id: Long, expectedGeneration: Long, attemptAt: Long): Int {
                if (expectedGeneration == 0L) groups.tryBeginRefresh(id, expectedGeneration, attemptAt)
                return groups.tryBeginRefresh(id, expectedGeneration, attemptAt)
            }
        }
        val updater = RawUpdater(client { _, _ -> error("unexpected download") }, competing, profiles)
        assertEquals(0, updater.refreshIfDue(group).getOrThrow())
        assertEquals(1L, groups.groups.single().refreshGeneration)
    }

    @Test
    fun `deleted and superseded groups discard both successful and failed downloads`() = runBlocking {
        for (replacement in listOf(null, group.copy(refreshGeneration = 2, lastRefreshErrorCode = "dns"))) {
            for (success in listOf(true, false)) {
                groups.insert(group)
                val transport = client { call, callback ->
                    groups.groups.clear()
                    if (replacement != null) groups.groups.add(replacement)
                    if (success) callback.onResponse(call, response()) else callback.onFailure(call, IOException())
                }
                var reconciliations = 0
                val updater = RawUpdater(
                    transport,
                    groups,
                    profiles,
                    reconcileCommittedSelections = { reconciliations++ },
                )

                val result = updater.refresh(group)

                if (success) assertEquals(0, result.getOrThrow()) else assertTrue(result.isFailure)
                assertEquals(1, reconciliations)
                assertTrue(profiles.profiles.isEmpty())
                assertEquals(replacement, groups.getById(group.id))
            }
        }
    }

    @Test
    fun `lost generation during profile replacement prevents stale metadata and reconciliation`() = runBlocking {
        val transport = client { call, callback -> callback.onResponse(call, response()) }
        val newer = group.copy(refreshGeneration = 2L, lastServerCount = 12)
        val profileDao = object : ProxyProfileDao by profiles {
            override suspend fun replaceForGroup(groupId: Long, profiles: List<ProxyProfile>) {
                assertEquals(group.id, groupId)
                assertEquals("Node", profiles.single().name)
                groups.update(newer)
            }
        }
        var reconciliations = 0
        val updater = RawUpdater(
            transport,
            groups,
            profileDao,
            reconcileCommittedSelections = { reconciliations++ },
        )
        assertEquals(0, updater.refresh(group).getOrThrow())
        assertEquals(newer, groups.getById(group.id))
        assertEquals(1, reconciliations)
    }

    @Test
    fun `missing group fails before scheduling network work`() = runBlocking {
        groups.delete(group)
        val updater = RawUpdater(client { _, _ -> error("unexpected call") }, groups, profiles)
        val failure = updater.refresh(group).exceptionOrNull()!!
        assertFalse(isTransientSubscriptionRefreshFailure(failure))
        assertTrue(failure.message.orEmpty().contains("superseded"))
    }

    @Test
    fun `transaction rechecks generation before replacing profiles and publishing selections`() = runBlocking {
        val database = mockk<SingboxDatabase>()
        val transport = client { call, callback -> callback.onResponse(call, response()) }
        mockkStatic("androidx.room.RoomDatabaseKt")
        try {
            for (generation in listOf(null, 2L, 1L)) {
                groups.insert(group)
                var reconciliations = 0
                coEvery { database.withTransaction(any<suspend () -> Unit>()) } coAnswers {
                    if (generation == null) {
                        groups.delete(group)
                    } else {
                        groups.update(group.copy(refreshGeneration = generation))
                    }
                    secondArg<suspend () -> Unit>().invoke()
                }
                val updater = RawUpdater(
                    transport,
                    groups,
                    profiles,
                    database = database,
                    reconcileCommittedSelections = { reconciliations++ },
                )

                val expected = if (generation == 1L) 1 else 0
                assertEquals(expected, updater.refresh(group).getOrThrow())
                assertEquals(expected, profiles.profiles.size)
                assertEquals(expected, groups.getById(group.id)?.lastServerCount ?: 0)
                assertEquals(expected + 1, reconciliations)
            }
        } finally {
            unmockkStatic("androidx.room.RoomDatabaseKt")
        }
    }

    // A group-specific exception retains its identity during coroutine stack trace recovery.
    private class DownloadFailure(val groupId: Long) : IOException("offline")

    @Test
    fun `failure to record status preserves original cause and avoids self suppression`() = runBlocking {
        val primary = DownloadFailure(group.id)
        val secondary = IllegalStateException("storage unavailable")
        for (statusError in listOf(primary, secondary)) {
            val dao = object : SubscriptionGroupDao by groups {
                override suspend fun getById(id: Long): SubscriptionGroup? {
                    val current = groups.getById(id)
                    if (current?.refreshGeneration == 1L) throw statusError
                    return current
                }
            }
            groups.insert(group)
            val updater = RawUpdater(client { call, callback -> callback.onFailure(call, primary) }, dao, profiles)
            assertSame(primary, updater.refresh(group).exceptionOrNull())
            assertEquals(if (statusError === primary) emptyList() else listOf(secondary), primary.suppressed.toList())
        }
    }

    @Test
    fun `late callbacks after cancellation release response without saving status or profiles`() = runBlocking {
        for (success in listOf(true, false)) {
            val pending = CompletableDeferred<Pair<Call, Callback>>()
            val transport = client { call, callback -> pending.complete(call to callback) }
            val updater = RawUpdater(transport, groups, profiles)
            val job = launch { updater.refresh(group) }
            val (call, callback) = withTimeout(5_000) { pending.await() }
            job.cancelAndJoin()

            if (success) callback.onResponse(call, response()) else callback.onFailure(call, IOException())
            assertTrue(job.isCancelled)
            assertNull(groups.getById(group.id)?.lastRefreshErrorCode)
            assertTrue(profiles.profiles.isEmpty())
        }
    }
}
