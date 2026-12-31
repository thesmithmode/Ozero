package ru.ozero.desktop

import java.net.SocketException
import java.net.UnknownHostException
import javax.net.ssl.SSLException
import kotlin.test.assertFailsWith
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.settings.DesktopSingboxShareLinkImporter
import ru.ozero.desktop.settings.DesktopSubscriptionClient
import ru.ozero.desktop.settings.DesktopSubscriptionGroup
import ru.ozero.desktop.settings.DesktopSubscriptionRefreshException
import ru.ozero.desktop.vpn.core.DesktopVpnController.State

class DesktopManualProxyOwnerTest {
    private val profile get() =
        DesktopSingboxShareLinkImporter.parse("""{"type":"tor","port":9050}""").profiles.single().profile

    @Test
    fun `app retries a network failure once through the verified proxy and stops on session loss`() {
        val owner = DesktopManualProxyOwner { FakeRuntime() }
        assertTrue(owner.start(profile))
        val group = DesktopSubscriptionGroup("sub", "Test", "https://fixture.invalid/list")
        val direct = mutableListOf<Call>()
        val attempts = mutableListOf<Call>()
        val transport = OkHttpClient.Builder().eventListener(object : EventListener() {
            override fun callStart(call: Call) {
                direct += call
            }
        }).addInterceptor { chain ->
            attempts += chain.call()
            if (attempts.size == 2) owner.networkChanged()
            throw UnknownHostException()
        }.build()
        val client = DesktopAppFactories().createSubscriptionClient(owner) { transport }
        assertFailsWith<DesktopSubscriptionRefreshException> { client.refresh(group) }
        assertEquals(2, attempts.size)
        assertEquals(listOf(attempts.first()), direct)
        assertTrue(attempts.last().isCanceled())
        assertFailsWith<DesktopSubscriptionRefreshException> {
            client.refresh(group.copy(updateWhenConnectedOnly = true))
        }
        assertEquals(2, attempts.size)
        assertTrue(owner.stop())
    }

    @Test
    fun `app never switches to the active proxy after cancellation or a nested TLS failure`() {
        val owner = DesktopManualProxyOwner { FakeRuntime() }
        assertTrue(owner.start(profile))
        val group = DesktopSubscriptionGroup("sub", "Test", "https://fixture.invalid/list")
        var attempts = 0
        val transport = OkHttpClient.Builder().addInterceptor { chain ->
            attempts++
            if (attempts == 1) chain.call().cancel()
            throw SocketException().apply { if (attempts > 1) initCause(SSLException("tls")) }
        }.build()
        val client = DesktopAppFactories().createSubscriptionClient(owner) { transport }
        repeat(2) { index ->
            assertFailsWith<DesktopSubscriptionRefreshException> { client.refresh(group) }
            assertEquals(index + 1, attempts)
        }
        assertTrue(owner.stop())
    }

    @Test fun `connected only refresh loses its active call and never switches to direct`() {
        val owner = DesktopManualProxyOwner { FakeRuntime() }
        assertTrue(owner.start(profile))
        var attempts = 0
        var cancelled = false
        val transport = OkHttpClient.Builder().addInterceptor { chain ->
            attempts++
            owner.networkChanged()
            cancelled = chain.call().isCanceled()
            throw SocketException()
        }.build()
        val client = DesktopSubscriptionClient(secureClient = transport, proxySession = owner::subscriptionSession)
        val group = DesktopSubscriptionGroup(
            "sub", "Test", "https://fixture.invalid/list", updateWhenConnectedOnly = true,
        )
        assertFailsWith<DesktopSubscriptionRefreshException> { client.refresh(group) }
        assertEquals(1, attempts)
        assertTrue(cancelled)
        assertFailsWith<DesktopSubscriptionRefreshException> { client.refresh(group) }
        assertEquals(1, attempts)
        assertTrue(owner.stop())
    }

    @Test fun `subscription calls are revoked with the endpoint even if the same port returns`() {
        val owner = DesktopManualProxyOwner { FakeRuntime() }
        assertNull(owner.subscriptionSession())
        assertTrue(owner.start(profile))
        var cancelled = 0
        val first = assertNotNull(owner.subscriptionSession())
        assertTrue(first.register { cancelled++ })
        owner.networkChanged()
        assertEquals(1, cancelled)
        assertNull(owner.subscriptionSession())
        assertTrue(owner.recheck())
        assertFalse(first.register { cancelled++ })
        val second = assertNotNull(owner.subscriptionSession())
        assertEquals(first.port, second.port)
        assertTrue(second.register { cancelled++ })
        assertTrue(owner.stop())
        assertEquals(2, cancelled)
        assertFalse(second.register { cancelled++ })
        assertNull(owner.subscriptionSession())
    }

    @Test fun `endpoint is published only after verified start and withdrawn on failed recheck`() {
        val runtime = FakeRuntime()
        val owner = DesktopManualProxyOwner { runtime }
        runtime.duringStart = { assertNull(owner.snapshot().endpoint) }
        assertTrue(owner.start(profile))
        assertEquals(10818, owner.snapshot().endpoint?.port)
        runtime.verified = false
        assertFalse(owner.recheck())
        assertNull(owner.snapshot().endpoint)
        assertEquals(State.FAILED, owner.snapshot().state)
    }

    @Test fun `cancel during start closes resources without publishing`() {
        val runtime = FakeRuntime()
        val owner = DesktopManualProxyOwner { runtime }
        runtime.duringStart = { owner.cancelStart() }
        assertFalse(owner.start(profile))
        assertTrue(runtime.closed)
        assertNull(owner.snapshot().endpoint)
        assertEquals(State.STOPPED, owner.snapshot().state)
    }

    @Test fun `stop during start requests cancellation without waiting for cleanup`() {
        val runtime = FakeRuntime()
        val owner = DesktopManualProxyOwner { runtime }
        runtime.duringStart = {
            assertFalse(owner.stop())
            assertEquals(1, runtime.cancellationRequests)
        }
        assertFalse(owner.start(profile))
        assertTrue(runtime.closed)
        assertEquals(State.STOPPED, owner.snapshot().state)
    }

    @Test fun `network change during start prevents publishing the old route`() {
        val runtime = FakeRuntime()
        val owner = DesktopManualProxyOwner { runtime }
        runtime.duringStart = { owner.networkChanged() }
        assertFalse(owner.start(profile))
        assertTrue(runtime.closed)
        assertNull(owner.snapshot().endpoint)
        assertEquals(State.STOPPED, owner.snapshot().state)
    }

    @Test fun `rejected commit closes verified resources without publishing`() {
        val runtime = FakeRuntime()
        val owner = DesktopManualProxyOwner { runtime }
        assertFalse(owner.start(profile) { false })
        assertTrue(runtime.closed)
        assertNull(owner.snapshot().endpoint)
        assertEquals(State.STOPPED, owner.snapshot().state)
    }

    @Test fun `network change withdraws endpoint until route is rechecked`() {
        val runtime = FakeRuntime()
        val owner = DesktopManualProxyOwner { runtime }
        assertTrue(owner.start(profile))
        owner.networkChanged()
        assertNull(owner.snapshot().endpoint)
        assertEquals(State.ACTIVE_UNVERIFIED, owner.snapshot().state)
        assertTrue(owner.recheck())
        assertEquals(10818, owner.snapshot().endpoint?.port)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `wake and network callbacks withdraw immediately and verify only the final route`() = runTest {
        val runtime = FakeRuntime()
        val owner = DesktopManualProxyOwner { runtime }
        assertTrue(owner.start(profile))
        var network = 0
        val checked = mutableListOf<Int>()
        runtime.duringRecheck = { checked += network }
        val changes = DesktopManualProxyNetworkChanges(this, owner) {}
        try {
            repeat(4) {
                network++
                changes.changed()
                assertNull(owner.snapshot().endpoint)
                assertFalse(changes.periodicRecheck())
                advanceTimeBy(80)
            }
            assertTrue(checked.isEmpty())
            advanceUntilIdle()
            assertEquals(listOf(4), checked)
            assertEquals(State.VERIFIED, owner.snapshot().state)
            changes.changed()
            assertTrue(owner.stop())
            assertTrue(owner.start(profile))
            advanceUntilIdle()
            assertEquals(listOf(4), checked)
        } finally {
            changes.close()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `changes during verification retry once without a queued third check`() = runTest {
        val runtime = FakeRuntime()
        val owner = DesktopManualProxyOwner { runtime }
        assertTrue(owner.start(profile))
        val changes = DesktopManualProxyNetworkChanges(this, owner) {}
        var calls = 0
        runtime.duringRecheck = {
            if (++calls == 1) repeat(5) { changes.changed() }
        }
        try {
            changes.changed()
            advanceUntilIdle()
            assertEquals(2, calls)
            assertEquals(State.VERIFIED, owner.snapshot().state)
        } finally {
            changes.close()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `a periodic check cannot retry on the intermediate network before the burst settles`() = runTest {
        val runtime = FakeRuntime()
        val owner = DesktopManualProxyOwner { runtime }
        assertTrue(owner.start(profile))
        val changes = DesktopManualProxyNetworkChanges(this, owner) {}
        var calls = 0
        runtime.duringRecheck = {
            if (++calls == 1) {
                changes.changed()
                runtime.verified = false
            }
        }
        try {
            assertFalse(changes.periodicRecheck())
            assertEquals(1, calls)
            assertEquals(State.ACTIVE_UNVERIFIED, owner.snapshot().state)
            advanceTimeBy(80)
            changes.changed()
            advanceTimeBy(149)
            assertEquals(1, calls)
            assertNull(owner.snapshot().endpoint)
            runtime.verified = true
            advanceTimeBy(1)
            runCurrent()
            assertEquals(2, calls)
            assertEquals(State.VERIFIED, owner.snapshot().state)
            advanceUntilIdle()
            assertEquals(2, calls)
        } finally {
            changes.close()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `a batch that expires during a periodic check is delivered after it releases ownership`() = runTest {
        val runtime = FakeRuntime()
        val owner = DesktopManualProxyOwner { runtime }
        assertTrue(owner.start(profile))
        val changes = DesktopManualProxyNetworkChanges(this, owner) {}
        var calls = 0
        runtime.duringRecheck = {
            if (++calls == 1) {
                changes.changed()
                advanceTimeBy(200)
            }
        }
        try {
            assertFalse(changes.periodicRecheck())
            assertEquals(1, calls)
            assertNull(owner.snapshot().endpoint)
            advanceUntilIdle()
            assertEquals(2, calls)
            assertEquals(State.VERIFIED, owner.snapshot().state)
        } finally {
            changes.close()
        }
    }

    @Test fun `closed network listener cannot withdraw the active endpoint`() = runTest {
        val owner = DesktopManualProxyOwner { FakeRuntime() }
        assertTrue(owner.start(profile))
        val before = owner.snapshot()
        val changes = DesktopManualProxyNetworkChanges(this, owner) {}
        changes.close()
        changes.changed()
        assertEquals(before, owner.snapshot())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `new listener picks up a pending check after the previous scope is cancelled`() = runTest {
        val runtime = FakeRuntime()
        val owner = DesktopManualProxyOwner { runtime }
        assertTrue(owner.start(profile))
        var calls = 0
        runtime.duringRecheck = { calls++ }
        val job = Job()
        val previous = DesktopManualProxyNetworkChanges(CoroutineScope(coroutineContext + job), owner) {}
        previous.changed()
        advanceTimeBy(80)
        job.cancel()
        val next = DesktopManualProxyNetworkChanges(this, owner) {}
        try {
            assertNull(owner.snapshot().endpoint)
            advanceUntilIdle()
            assertEquals(1, calls)
            assertEquals(State.VERIFIED, owner.snapshot().state)
            previous.changed()
            assertEquals(State.VERIFIED, owner.snapshot().state)
        } finally {
            next.close()
        }
    }

    @Test fun `network changes during a recheck cause one retry for the latest revision`() {
        val runtime = FakeRuntime()
        val owner = DesktopManualProxyOwner { runtime }
        assertTrue(owner.start(profile))
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val retryEntered = java.util.concurrent.CountDownLatch(1)
        val retryRelease = java.util.concurrent.CountDownLatch(1)
        val calls = java.util.concurrent.atomic.AtomicInteger()
        runtime.duringRecheck = {
            if (calls.incrementAndGet() == 1) {
                entered.countDown()
                release.await()
            } else {
                retryEntered.countDown()
                retryRelease.await()
            }
        }
        val worker = Thread { owner.recheck() }.apply { isDaemon = true }
        worker.start()
        try {
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            repeat(3) {
                owner.networkChanged()
                assertFalse(owner.recheck())
            }
            release.countDown()
            assertTrue(retryEntered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            assertNull(owner.snapshot().endpoint)
            assertEquals(State.ACTIVE_UNVERIFIED, owner.snapshot().state)
        } finally {
            release.countDown()
            retryRelease.countDown()
            worker.join(5000)
        }
        assertFalse(worker.isAlive)
        assertEquals(2, calls.get())
        assertEquals(10818, owner.snapshot().endpoint?.port)
        assertEquals(State.VERIFIED, owner.snapshot().state)
    }

    @Test fun `stopping and replacing a service prevents a stale recheck from retrying or publishing`() {
        val old = FakeRuntime()
        val replacement = FakeRuntime()
        var next = old
        val owner = DesktopManualProxyOwner { next }
        assertTrue(owner.start(profile))
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val calls = java.util.concurrent.atomic.AtomicInteger()
        old.duringRecheck = {
            calls.incrementAndGet()
            entered.countDown()
            release.await()
        }
        val worker = Thread { owner.recheck() }.apply { isDaemon = true }
        worker.start()
        try {
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            owner.networkChanged()
            assertFalse(owner.recheck())
            assertTrue(owner.stop())
            next = replacement
            assertTrue(owner.start(profile))
        } finally {
            release.countDown()
            worker.join(5000)
        }
        assertFalse(worker.isAlive)
        assertEquals(1, calls.get())
        assertEquals(State.VERIFIED, owner.snapshot().state)
        assertEquals(10818, owner.snapshot().endpoint?.port)
    }

    @Test fun `failed close retains ownership for retry`() {
        val runtime = FakeRuntime()
        val owner = DesktopManualProxyOwner { runtime }
        assertTrue(owner.start(profile))
        runtime.failClose = true
        assertFalse(owner.stop())
        assertEquals(State.FAILED, owner.snapshot().state)
        assertNull(owner.snapshot().endpoint)
        runtime.failClose = false
        assertTrue(owner.stop())
        assertEquals(State.STOPPED, owner.snapshot().state)
    }

    private class FakeRuntime : DesktopManualProxyService {
        var duringStart: () -> Unit = {}
        var duringRecheck: () -> Unit = {}
        var verified = true
        var closed = false
        var failClose = false
        var cancellationRequests = 0
        override fun start(profile: SingboxDesktopProfile): Int {
            duringStart()
            return 10818
        }
        override fun recheck(): Boolean {
            duringRecheck()
            return verified
        }
        override fun cancelStart() {
            cancellationRequests++
        }
        override fun close() {
            check(!failClose)
            closed = true
        }
    }
}

class DesktopManualProxyAdmissionTest {
    @Test fun `proxy status uses the shared localized label`() {
        kotlin.test.assertEquals("main_proxy_endpoint_title", desktopHomeStatusKey("Локальный SOCKS5 запущен"))
    }

    @Test fun `automatic engine selection excludes a pinned local proxy`() {
        kotlin.test.assertFalse(desktopAutoMayUseSingbox(localProxy = true, automaticEngine = true))
        kotlin.test.assertTrue(desktopAutoMayUseSingbox(localProxy = false, automaticEngine = true))
        kotlin.test.assertTrue(desktopAutoMayUseSingbox(localProxy = true, automaticEngine = false))
    }

    @Test fun `local profiles require a manual singbox engine without chains`() {
        kotlin.test.assertTrue(desktopManualProxyAllowed("SINGBOX", false, false, false))
        kotlin.test.assertFalse(desktopManualProxyAllowed(null, false, false, false))
        kotlin.test.assertFalse(desktopManualProxyAllowed("WARP", false, false, false))
        kotlin.test.assertFalse(desktopManualProxyAllowed("SINGBOX", true, false, false))
        kotlin.test.assertFalse(desktopManualProxyAllowed("SINGBOX", false, true, false))
        kotlin.test.assertFalse(desktopManualProxyAllowed("SINGBOX", false, false, true))
    }
}
