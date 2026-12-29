package ru.ozero.enginegfvpn

import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.Messenger
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork
import ru.ozero.enginescore.EnginePlugin
import ru.ozero.enginescore.EngineStats
import ru.ozero.enginescore.ExitNodeStrategy
import ru.ozero.enginescore.ProbeResult
import ru.ozero.enginescore.TunAttachResult
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit

abstract class GfVpnEngineSessionFixture {
    protected lateinit var connection: ServiceConnection
    protected lateinit var runtime: GfVpnRuntime
    protected lateinit var engine: GfVpnEngine
    protected lateinit var remote: Messenger
    protected lateinit var replies: Messenger
    protected lateinit var context: Context
    protected val component get() = ComponentName(context, GfVpnProcessService::class.java)
    protected val main get() = shadowOf(Looper.getMainLooper())
    protected val requests = mutableListOf<Int>()
    protected var unbinds = 0
    protected var respond = true
    protected var rejected = -1
    protected var latency = 17L
    protected var sessionPort = 1080

    @Before
    fun setUp() {
        context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun getApplicationContext(): Context = this
            override fun bindService(intent: Intent, conn: ServiceConnection, flags: Int): Boolean {
                connection = conn
                return true
            }

            override fun unbindService(conn: ServiceConnection) {
                unbinds++
            }
        }
        runtime = GfVpnRuntime(context)
        engine = GfVpnEngine(context)
        remote = Messenger(
            Handler(Looper.getMainLooper()) { request ->
                requests += request.what
                replies = request.replyTo
                if (
                    respond &&
                    request.what !in listOf(GfVpnProcessService.ABORT, GfVpnProcessService.CAPTCHA_DISMISS)
                ) {
                    replies.send(
                        Message.obtain(null, GfVpnProcessService.RESULT).apply {
                            data = Bundle().apply {
                                putInt("requestId", request.arg1)
                                putBoolean("ok", request.what != rejected)
                                putString("error", "rejected")
                                putInt("port", sessionPort)
                                putString("username", "user")
                                putString("password", "pass")
                                putLong("latencyMs", latency)
                                putLong("bytesIn", 400)
                                putLong("bytesOut", 250)
                            }
                        },
                    )
                }
                true
            },
        )
    }

    @After
    fun tearDown() {
        runtime.close()
        main.idle()
    }

    protected fun start(): CompletableFuture<GfVpnRuntime.Session> {
        val started = runtime.start("RU", "client")
        main.idle()
        connection.onServiceConnected(component, remote.binder)
        main.idle()
        return started
    }

    protected fun challenge(url: String?) {
        replies.send(
            Message.obtain(null, GfVpnProcessService.CAPTCHA_EVENT).apply {
                data = Bundle().apply { putString("url", url) }
            },
        )
        main.idle()
    }

    protected fun attachSession() {
        val session = start().get(1, TimeUnit.SECONDS)
        for ((key, value) in mapOf("runtime" to runtime, "sdkSession" to session, "attached" to true)) {
            GfVpnEngine::class.java.getDeclaredField(key).apply { isAccessible = true }.set(engine, value)
        }
    }

    protected suspend fun awaitRefreshes(count: Int) = withTimeout(5000L) {
        while (requests.count { it == GfVpnProcessService.NETWORK_CHANGED } < count) {
            main.idle()
            yield()
        }
        val lock = GfVpnEngine::class.java.getDeclaredField("mutex").apply {
            isAccessible = true
        }.get(engine) as kotlinx.coroutines.sync.Mutex
        drain { lock.withLock { } }
    }

    protected suspend fun <T> drain(block: suspend () -> T): T = coroutineScope {
        withTimeout(5000L) {
            val result = async(start = CoroutineStart.UNDISPATCHED) { block() }
            while (!result.isCompleted) {
                main.idle()
                yield()
            }
            main.idle()
            result.await()
        }
    }

    protected fun failure(result: CompletableFuture<*>): String? = try {
        result.get(1, TimeUnit.SECONDS)
        throw AssertionError("Expected failed request")
    } catch (error: ExecutionException) {
        error.cause?.message
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class GfVpnEngineSessionTest : GfVpnEngineSessionFixture() {
    @Test
    fun `probe records evidence and retains last counters across a remote failure`() = runBlocking {
        attachSession()
        assertEquals(ProbeResult.Success(17), drain { engine.probe() })
        assertEquals(EngineStats(bytesIn = 400, bytesOut = 250), engine.stats().value)
        rejected = GfVpnProcessService.PROBE_TUN
        assertTrue(drain { engine.probe() } is ProbeResult.Failure)
        assertEquals(400L, engine.stats().value.bytesIn)
        rejected = -1
        assertEquals(EnginePlugin.ReadyResult.Ready, drain { engine.awaitReady() })
        assertEquals(TunAttachResult.Failure("TUN already attached"), engine.attachTun(-1))
        assertEquals(ExitNodeStrategy.Unavailable("gfVPN session unavailable"), engine.exitNodeStrategy(1))
        drain { engine.stop() }
        assertEquals(EngineStats(), engine.stats().value)
        assertTrue(engine.isStoppedForRetry())
        assertEquals(1, unbinds)
        assertEquals(ProbeResult.Failure("gfVPN not started"), engine.probe())
    }

    @Test
    fun `stop aborts pending probe without waiting for remote and releases exactly once`() = runBlocking {
        attachSession()
        respond = false
        val probe = async(start = CoroutineStart.UNDISPATCHED) { engine.probe() }
        main.idle()
        assertFalse(probe.isCompleted)
        drain { engine.stop() }
        assertTrue(probe.await() is ProbeResult.Failure)
        engine.stop()
        main.idle()
        assertEquals(1, requests.count { it == GfVpnProcessService.ABORT })
        assertEquals(1, unbinds)
        assertEquals(EngineStats(), engine.stats().value)
    }

    @Test
    fun `rejected stop clears an earlier stop confirmation`() = runBlocking {
        attachSession()
        rejected = GfVpnProcessService.STOP
        drain { engine.stop() }
        assertFalse(engine.isStoppedForRetry())
        assertEquals(1, requests.count { it == GfVpnProcessService.STOP })
        assertEquals(1, unbinds)
    }

    @Test
    fun `rejected stop releases a quiet session once and ignores a duplicate worker reply`() {
        start().get(1, TimeUnit.SECONDS)
        rejected = GfVpnProcessService.STOP
        val stopping = runtime.stop()
        main.idle()
        assertEquals("gfVPN: rejected", failure(stopping))
        assertEquals(1, unbinds)
        replies.send(
            Message.obtain(null, GfVpnProcessService.RESULT).apply {
                data = Bundle().apply {
                    putInt("requestId", 2)
                    putBoolean("ok", true)
                }
            },
        )
        runtime.close()
        main.idle()
        assertEquals(1, requests.count { it == GfVpnProcessService.STOP })
        assertEquals(1, requests.count { it == GfVpnProcessService.ABORT })
        assertEquals(1, unbinds)
        assertEquals("gfVPN: rejected", failure(stopping))
    }

    @Test
    fun `binding failures release before late callbacks can reconnect`() {
        val failures = listOf<Pair<String, (ServiceConnection) -> Unit>>(
            "gfVPN process disconnected" to { conn: ServiceConnection -> conn.onServiceDisconnected(component) },
            "gfVPN process binding died" to { conn: ServiceConnection -> conn.onBindingDied(component) },
            "gfVPN process returned no binder" to { conn: ServiceConnection -> conn.onNullBinding(component) },
        )
        failures.forEachIndexed { index, (reason, disconnect) ->
            runtime = GfVpnRuntime(context)
            val started = runtime.start("RU", "client")
            main.idle()
            disconnect(connection)
            connection.onServiceConnected(component, remote.binder)
            main.idle()
            assertEquals(reason, failure(started))
            assertEquals(index + 1, unbinds)
            assertTrue(requests.isEmpty())
        }
    }

    @Test
    fun `challenge extends startup deadline only once and clears on expiry`() {
        respond = false
        val started = start()
        challenge("http://localhost:1234/")
        assertEquals("http://localhost:1234/", GfVpnCaptchaState.challenge.value?.url)
        main.idleFor(125, TimeUnit.SECONDS)
        assertFalse(started.isDone)
        main.idleFor(180, TimeUnit.SECONDS)
        assertEquals("gfVPN verification startup timed out", failure(started))
        assertNull(GfVpnCaptchaState.challenge.value)
        assertEquals(1, unbinds)
    }

    @Test
    fun `invalid challenge and user dismissal notify worker but resolution does not`() {
        start().get(1, TimeUnit.SECONDS)
        challenge("https://example.invalid:443/")
        assertNull(GfVpnCaptchaState.challenge.value)
        challenge("http://localhost:1234/")
        GfVpnCaptchaState.cancel(requireNotNull(GfVpnCaptchaState.challenge.value))
        main.idle()
        challenge("http://localhost:1234/")
        challenge("")
        challenge(null)
        assertNull(GfVpnCaptchaState.challenge.value)
        assertEquals(2, requests.count { it == GfVpnProcessService.CAPTCHA_DISMISS })
    }

    @Test
    fun `failed startup aborts and a fresh runtime can reconnect`() {
        rejected = GfVpnProcessService.START
        assertEquals("gfVPN: rejected", failure(start()))
        assertEquals(1, unbinds)
        runtime = GfVpnRuntime(context)
        rejected = -1
        assertEquals(1080, start().get(1, TimeUnit.SECONDS).port)
        val repeated = runtime.start("RU", "client")
        main.idle()
        assertEquals("Invalid runtime state", failure(repeated))
        val probe = runtime.probe()
        main.idle()
        assertEquals(17L, probe.get(1, TimeUnit.SECONDS).toLong())
        latency = -1
        val invalid = runtime.probe()
        main.idle()
        assertEquals("Invalid SDK probe evidence", failure(invalid))
    }

    @Test
    fun `unanswered probe expires and overlapping requests cannot replace it`() {
        start().get(1, TimeUnit.SECONDS)
        respond = false
        val probe = runtime.probe()
        val overlapping = runtime.networkChanged()
        main.idle()
        assertEquals("Invalid runtime state", failure(overlapping))
        main.idleFor(15, TimeUnit.SECONDS)
        assertEquals("gfVPN probe timed out", failure(probe))
        assertEquals(1, unbinds)
    }

    @Test
    fun `cancelling pending operations releases the process and discards late results`() {
        val operations = listOf<(GfVpnRuntime) -> CompletableFuture<*>>(
            { it.probe() },
            { it.probeWithStats() },
            { it.networkChanged() },
            { it.stop() },
        )
        operations.forEachIndexed { index, operation ->
            respond = true
            runtime = GfVpnRuntime(context)
            start().get(1, TimeUnit.SECONDS)
            respond = false
            val pending = operation(runtime)
            main.idle()
            assertTrue(pending.cancel(true))
            main.idle()
            replies.send(
                Message.obtain(null, GfVpnProcessService.RESULT).apply {
                    data = Bundle().apply {
                        putInt("requestId", 2)
                        putBoolean("ok", true)
                    }
                },
            )
            main.idle()
            assertTrue(pending.isCancelled)
            assertEquals(index + 1, unbinds)
        }
    }

    @Test
    fun `cancelled startup prevents late binding and challenge delivery`() {
        respond = false
        val pending = start()
        assertTrue(pending.cancel(true))
        main.idle()
        connection.onServiceConnected(component, remote.binder)
        challenge("http://localhost:1234/")
        assertNull(GfVpnCaptchaState.challenge.value)
        assertEquals(1, unbinds)
        assertEquals(1, requests.count { it == GfVpnProcessService.START })
    }

    @Test
    fun `exit lookup fails closed when the session proxy disappears`() = runBlocking {
        sessionPort = java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { it.localPort }
        attachSession()
        assertEquals(ExitNodeStrategy.Unavailable("gfVPN exit IP lookup failed"), engine.exitNodeStrategy(0))
        drain { engine.stop() }
        assertEquals(1, unbinds)
    }

    @Test
    fun `readiness gives up after four failed route checks`() = runTest {
        attachSession()
        rejected = GfVpnProcessService.PROBE_TUN
        val pending = async(start = CoroutineStart.UNDISPATCHED) { engine.awaitReady() }
        repeat(4) {
            main.idle()
            testScheduler.runCurrent()
            testScheduler.advanceTimeBy(500)
            testScheduler.runCurrent()
        }
        assertEquals(EnginePlugin.ReadyResult.Timeout("gfVPN route unavailable"), pending.await())
        assertEquals(4, requests.count { it == GfVpnProcessService.PROBE_TUN })
    }

    @Test
    fun `readiness stops retrying after its owning session disappears`() = runTest {
        attachSession()
        rejected = GfVpnProcessService.PROBE_TUN
        val pending = async(start = CoroutineStart.UNDISPATCHED) { engine.awaitReady() }
        main.idle()
        testScheduler.runCurrent()
        drain { engine.stop() }
        assertEquals(EnginePlugin.ReadyResult.Timeout("gfVPN route unavailable"), pending.await())
        assertEquals(1, requests.count { it == GfVpnProcessService.PROBE_TUN })
    }

    @Test
    fun `manual challenge timeout prevents route probing`() = runTest {
        attachSession()
        challenge("http://localhost:1234/")
        assertEquals(ProbeResult.Failure("gfVPN manual verification timed out"), engine.probe())
        assertFalse(requests.contains(GfVpnProcessService.PROBE_TUN))
    }

    @Test
    fun `cancelling probe and stop propagates cancellation and releases runtime`() = runBlocking {
        attachSession()
        respond = false
        val probing = async(start = CoroutineStart.UNDISPATCHED) { engine.probe() }
        main.idle()
        probing.cancelAndJoin()
        main.idle()
        assertTrue(probing.isCancelled)
        assertEquals(1, unbinds)
        runtime = GfVpnRuntime(context)
        respond = true
        attachSession()
        respond = false
        val stopping = async(start = CoroutineStart.UNDISPATCHED) { engine.stop() }
        main.idle()
        stopping.cancelAndJoin()
        main.idle()
        assertTrue(stopping.isCancelled)
        assertEquals(2, unbinds)
        assertEquals(ProbeResult.Failure("gfVPN not started"), engine.probe())
    }

    @Test
    fun `challenge resolved after session replacement cannot send an old probe`() = runBlocking {
        attachSession()
        challenge("http://127.0.0.1:1234/")
        val blocked = async(start = CoroutineStart.UNDISPATCHED) { engine.probe() }
        assertFalse(blocked.isCompleted)
        drain { engine.stop() }
        assertEquals(ProbeResult.Failure("gfVPN session changed"), blocked.await())
        assertFalse(requests.contains(GfVpnProcessService.PROBE_TUN))
    }

    @Test
    fun `disconnected and superseded requests cannot reissue an earlier start`() {
        val early = runtime.probe()
        main.idle()
        assertEquals("Invalid runtime state", failure(early))
        runtime.close()
        val late = runtime.start("RU", "client")
        main.idle()
        assertEquals("Invalid runtime state", failure(late))
        assertTrue(requests.isEmpty())

        runtime = GfVpnRuntime(context)
        start().get(1, TimeUnit.SECONDS)
        connection.onServiceConnected(component, remote.binder)
        main.idle()
        assertEquals(listOf(GfVpnProcessService.START), requests)
        respond = false
        val hanging = runtime.networkChanged()
        main.idle()
        challenge("http://localhost:1234/")
        assertFalse(requireNotNull(GfVpnCaptchaState.challenge.value).permits("http://127.0.0.1:1234/"))
        challenge(null)
        main.idleFor(15, TimeUnit.SECONDS)
        assertEquals("gfVPN network-changed timed out", failure(hanging))
        assertEquals(1, unbinds)
    }

    @Test
    fun `closing the session before a queued dismissal prevents late IPC`() {
        start().get(1, TimeUnit.SECONDS)
        challenge("http://localhost:1234/")
        val active = requireNotNull(GfVpnCaptchaState.challenge.value)
        runtime.close()
        GfVpnCaptchaState.cancel(active)
        main.idle()
        assertFalse(requests.contains(GfVpnProcessService.CAPTCHA_DISMISS))
        assertEquals(1, unbinds)
    }

    @Test
    fun `dismissal during binding and invalid prebind events never dispatch an SDK call`() {
        val pending = runtime.start("RU", "client")
        main.idle()
        val field = GfVpnRuntime::class.java.getDeclaredField("replies").apply { isAccessible = true }
        replies = field.get(runtime) as Messenger
        challenge("https://example.invalid:8443/")
        assertFalse(pending.isDone)
        assertTrue(requests.isEmpty())
        assertNull(GfVpnCaptchaState.challenge.value)
        connection.onServiceConnected(component, remote.binder)
        main.idle()
        assertEquals(1080, pending.get().port)
        assertEquals(listOf(GfVpnProcessService.START), requests)
    }

    @Test
    fun `stop while idle owner lock is held waits without sending an abort`() = runBlocking {
        val lock = GfVpnEngine::class.java.getDeclaredField("mutex").apply {
            isAccessible = true
        }.get(engine) as kotlinx.coroutines.sync.Mutex
        lock.lock()
        val stop = async(start = CoroutineStart.UNDISPATCHED) { engine.stop() }
        assertFalse(stop.isCompleted)
        lock.unlock()
        stop.await()
        main.idle()
        assertTrue(requests.isEmpty())
        assertEquals(0, unbinds)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class GfVpnEngineNetworkSessionTest : GfVpnEngineSessionFixture() {
    @Test
    fun `network callbacks retry after rejected refresh and are removed on failed stop`() = runBlocking {
        attachSession()
        try {
            val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val connectivity = shadowOf(manager)
            val before = connectivity.networkCallbacks.toSet()
            GfVpnEngine::class.java.getDeclaredMethod("observeNetworks", GfVpnRuntime::class.java).apply {
                isAccessible = true
            }.invoke(engine, runtime)
            val listeners = connectivity.networkCallbacks - before
            assertEquals(2, listeners.size)
            val network = ShadowNetwork.newInstance(901)
            rejected = GfVpnProcessService.NETWORK_CHANGED
            listeners.forEach { it.onLinkPropertiesChanged(network, LinkProperties()) }
            awaitRefreshes(1)
            rejected = -1
            listeners.forEach { it.onAvailable(network) }
            awaitRefreshes(2)
            listeners.forEachIndexed { index, listener ->
                listener.onLost(network)
                awaitRefreshes(3 + index)
            }
            assertEquals(4, requests.count { it == GfVpnProcessService.NETWORK_CHANGED })
            rejected = GfVpnProcessService.STOP
            drain { engine.stop() }
            assertFalse(engine.isStoppedForRetry())
            assertEquals(1, requests.count { it == GfVpnProcessService.STOP })
            assertEquals(before, connectivity.networkCallbacks)
            assertEquals(1, unbinds)
            assertEquals(ProbeResult.Failure("gfVPN not started"), engine.probe())
        } finally {
            runtime.close()
            drain { engine.stop() }
        }
    }

    @Test
    fun `absent connectivity manager does not prevent session cleanup`() = runBlocking {
        val noNetwork = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getSystemService(name: String): Any? =
                if (name == Context.CONNECTIVITY_SERVICE) null else super.getSystemService(name)
        }
        engine = GfVpnEngine(noNetwork)
        attachSession()
        GfVpnEngine::class.java.getDeclaredMethod("observeNetworks", GfVpnRuntime::class.java).apply {
            isAccessible = true
        }.invoke(engine, runtime)
        assertEquals(ProbeResult.Success(17), drain { engine.probe() })
        drain { engine.stop() }
        assertEquals(1, unbinds)
    }

    @Test
    fun `old and unattached network callbacks do not refresh a different session`() = runBlocking {
        attachSession()
        val notify = GfVpnEngine::class.java.getDeclaredMethod(
            "notifyChanged", GfVpnRuntime::class.java, kotlin.coroutines.Continuation::class.java,
        ).apply { isAccessible = true }
        suspend fun deliver(owner: GfVpnRuntime) =
            kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<Unit> {
                notify.invoke(engine, owner, it)
            }
        val old = GfVpnRuntime(context)
        deliver(old)
        old.close()
        GfVpnEngine::class.java.getDeclaredField("attached").apply { isAccessible = true }.setBoolean(engine, false)
        deliver(runtime)
        main.idle()
        assertFalse(requests.contains(GfVpnProcessService.NETWORK_CHANGED))
        drain { engine.stop() }
    }
}
