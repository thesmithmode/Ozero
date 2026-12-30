package ru.ozero.singboxsubscription

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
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
import ru.ozero.singboxroom.dao.SubscriptionGroupDao
import ru.ozero.singboxroom.entity.SubscriptionGroup

class RawUpdaterCoalescingTest {
    @Test
    fun `waiting insecure retry does not use a changed source`() = runBlocking {
        val group = SubscriptionGroup(id = 1, name = "Remote", subscriptionUrl = "https://example.com/a")
        val groups = FakeSubscriptionGroupDao().apply { groups.add(group) }
        val pending = CompletableDeferred<Pair<Call, Callback>>()
        val call = mockk<Call>(relaxed = true)
        val secure = mockk<OkHttpClient>()
        val insecure = mockk<OkHttpClient>()
        every { secure.newCall(any()) } returns call
        every { call.enqueue(any()) } answers {
            pending.complete(call to firstArg())
            Unit
        }
        val updater = RawUpdater(secure, groups, FakeProxyProfileDao(), insecureOkHttpClient = insecure)
        val first = async { updater.refreshIfDue(group) }
        val (request, callback) = withTimeout(5_000) { pending.await() }
        val second = async(start = CoroutineStart.UNDISPATCHED) { updater.refresh(group, allowInsecureRetry = true) }
        groups.update(groups.getById(group.id)!!.copy(subscriptionUrl = "https://example.com/c"))
        callback.onFailure(request, IOException("offline"))
        withTimeout(5_000) {
            first.await()
            assertTrue(second.await().isFailure)
        }
        verify(exactly = 0) { insecure.newCall(any()) }
    }

    @Test
    fun `waiting refresh rechecks source changed during begin`() = runBlocking {
        val group = SubscriptionGroup(id = 1, name = "Remote", subscriptionUrl = "https://example.com/a")
        val groups = FakeSubscriptionGroupDao().apply { groups.add(group) }
        var begins = 0
        val racingGroups = object : SubscriptionGroupDao by groups {
            override suspend fun tryBeginRefresh(id: Long, expectedGeneration: Long, attemptAt: Long): Int {
                if (++begins == 2) {
                    groups.update(groups.getById(id)!!.copy(subscriptionUrl = "https://example.com/c"))
                }
                return groups.tryBeginRefresh(id, expectedGeneration, attemptAt)
            }
        }
        val pending = CompletableDeferred<Pair<Call, Callback>>()
        val next = CompletableDeferred<Pair<Call, Callback>>()
        val firstCall = mockk<Call>(relaxed = true)
        val nextCall = mockk<Call>(relaxed = true)
        val client = mockk<OkHttpClient>()
        every { client.newCall(match { it.url.toString() == "https://example.com/a" }) } returns firstCall
        every { client.newCall(match { it.url.toString() == "https://example.com/c" }) } returns nextCall
        every { firstCall.enqueue(any()) } answers {
            pending.complete(firstCall to firstArg())
            Unit
        }
        every { nextCall.enqueue(any()) } answers {
            next.complete(nextCall to firstArg())
            Unit
        }
        val updater = RawUpdater(client, racingGroups, FakeProxyProfileDao())
        val first = async { updater.refreshIfDue(group) }
        val (callA, callbackA) = withTimeout(5_000) { pending.await() }
        val second = async(start = CoroutineStart.UNDISPATCHED) {
            updater.refresh(group.copy(subscriptionUrl = "https://example.com/b"))
        }
        callbackA.onFailure(callA, IOException("offline"))
        val (callC, callbackC) = withTimeout(5_000) { next.await() }
        callbackC.onFailure(callC, IOException("offline"))
        withTimeout(5_000) {
            first.await()
            second.await()
        }
        verify(exactly = 1) { client.newCall(match { it.url.toString() == "https://example.com/a" }) }
        verify(exactly = 1) { client.newCall(match { it.url.toString() == "https://example.com/c" }) }
    }

    @Test
    fun `waiting manual request uses current source when all three snapshots differ`() = runBlocking {
        val group = SubscriptionGroup(id = 1, name = "Remote", subscriptionUrl = "https://example.com/a")
        val groups = FakeSubscriptionGroupDao().apply { groups.add(group) }
        val pending = CompletableDeferred<Pair<Call, Callback>>()
        val next = CompletableDeferred<Pair<Call, Callback>>()
        val firstCall = mockk<Call>(relaxed = true)
        val nextCall = mockk<Call>(relaxed = true)
        val client = mockk<OkHttpClient>()
        every { client.newCall(match { it.url.toString() == "https://example.com/a" }) } returns firstCall
        every { client.newCall(match { it.url.toString() == "https://example.com/c" }) } returns nextCall
        every { firstCall.enqueue(any()) } answers {
            pending.complete(firstCall to firstArg())
            Unit
        }
        every { nextCall.enqueue(any()) } answers {
            next.complete(nextCall to firstArg())
            Unit
        }
        val updater = RawUpdater(client, groups, FakeProxyProfileDao())
        val first = async { updater.refreshIfDue(group) }
        val (callA, callbackA) = withTimeout(5_000) { pending.await() }
        groups.update(groups.getById(group.id)!!.copy(subscriptionUrl = "https://example.com/c"))
        val second = async(start = CoroutineStart.UNDISPATCHED) {
            updater.refresh(group.copy(subscriptionUrl = "https://example.com/b"))
        }
        callbackA.onFailure(callA, IOException("offline"))
        val (callC, callbackC) = withTimeout(5_000) { next.await() }
        callbackC.onFailure(callC, IOException("offline"))
        withTimeout(5_000) {
            first.await()
            second.await()
        }
        verify(exactly = 1) { client.newCall(match { it.url.toString() == "https://example.com/c" }) }
        verify(exactly = 0) { client.newCall(match { it.url.toString() == "https://example.com/b" }) }
    }

    @Test
    fun `waiting manual refresh uses changed source and TLS setting`() = runBlocking {
        val group = SubscriptionGroup(
            id = 1,
            name = "Remote",
            subscriptionUrl = "https://example.com/old",
            allowInsecureTls = true,
        )
        val groups = FakeSubscriptionGroupDao().apply { groups.add(group) }
        val oldPending = CompletableDeferred<Pair<Call, Callback>>()
        val newPending = CompletableDeferred<Pair<Call, Callback>>()
        val oldCall = mockk<Call>(relaxed = true)
        val newCall = mockk<Call>(relaxed = true)
        val secure = mockk<OkHttpClient>()
        val insecure = mockk<OkHttpClient>()
        every { secure.newCall(match { it.url.toString() == "https://example.com/old" }) } returns oldCall
        every { secure.newCall(match { it.url.toString() == "https://example.com/new" }) } returns newCall
        every { oldCall.enqueue(any()) } answers {
            oldPending.complete(oldCall to firstArg())
            Unit
        }
        every { newCall.enqueue(any()) } answers {
            newPending.complete(newCall to firstArg())
            Unit
        }
        val updater = RawUpdater(secure, groups, FakeProxyProfileDao(), insecureOkHttpClient = insecure)
        val first = async { updater.refreshIfDue(group) }
        val (oldRequest, oldCallback) = withTimeout(5_000) { oldPending.await() }
        val second = async(start = CoroutineStart.UNDISPATCHED) { updater.refresh(group) }
        groups.update(
            groups.getById(group.id)!!.copy(subscriptionUrl = "https://example.com/new", allowInsecureTls = false),
        )
        oldCallback.onFailure(oldRequest, IOException("offline"))
        val (newRequest, newCallback) = withTimeout(5_000) { newPending.await() }
        newCallback.onFailure(newRequest, IOException("offline"))
        withTimeout(5_000) {
            first.await()
            second.await()
        }
        verify(exactly = 1) { secure.newCall(match { it.url.toString() == "https://example.com/old" }) }
        verify(exactly = 1) { secure.newCall(match { it.url.toString() == "https://example.com/new" }) }
        verify(exactly = 0) { insecure.newCall(any()) }
    }

    @Test
    fun `manual and scheduled overlap share success or failure in either order`() = runBlocking {
        for ((scheduledFirst, success) in listOf(true to true, true to false, false to true, false to false)) {
            val group = SubscriptionGroup(id = 1, name = "Remote", subscriptionUrl = "https://example.com/sub")
            val groups = FakeSubscriptionGroupDao().apply { groups.add(group) }
            val profiles = FakeProxyProfileDao()
            val pending = CompletableDeferred<Pair<Call, Callback>>()
            val call = mockk<Call>(relaxed = true)
            val client = mockk<OkHttpClient>()
            every { client.newCall(any()) } returns call
            every { call.enqueue(any()) } answers {
                pending.complete(call to firstArg())
                Unit
            }
            val updater = RawUpdater(client, groups, profiles)
            val first = async { if (scheduledFirst) updater.refreshIfDue(group) else updater.refresh(group) }
            val (request, callback) = withTimeout(5_000) { pending.await() }
            val second = async(start = CoroutineStart.UNDISPATCHED) {
                if (scheduledFirst) updater.refresh(group) else updater.refreshIfDue(group)
            }
            if (success) {
                val body = "vless://aaaaaaaa-1111-1111-1111-aaaaaaaaaaaa@node.example:443?type=tcp&security=none#Node"
                callback.onResponse(
                    request,
                    Response.Builder().request(Request.Builder().url(group.subscriptionUrl).build())
                        .protocol(Protocol.HTTP_1_1).code(200).message("OK").body(body.toResponseBody()).build(),
                )
            } else {
                callback.onFailure(request, IOException("offline"))
            }
            val results = withTimeout(5_000) { listOf(first.await(), second.await()) }
            assertTrue(results.all { it.isSuccess == success })
            if (success) assertEquals(listOf(1, 1), results.map { it.getOrThrow() })
            verify(exactly = 1) { client.newCall(any()) }
        }
    }
}
