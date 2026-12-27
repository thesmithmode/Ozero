package ru.ozero.enginegfvpn

import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.content.res.AssetManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.Messenger
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBuild
import ru.ozero.enginescore.ChainOrchestrator
import ru.ozero.enginescore.ChainResult
import ru.ozero.enginescore.ChainStep
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.EnginePlugin
import ru.ozero.enginescore.ProbeResult
import ru.ozero.enginescore.StartResult
import ru.ozero.enginescore.TunAttachResult
import ru.ozero.enginescore.Upstream
import ru.ozero.enginescore.settings.GfVpnOptions
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.SettingsRepository
import java.lang.reflect.Proxy

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class GfVpnEngineBindingTest {
    @get:Rule val folder = TemporaryFolder()
    private lateinit var originalAbis: Array<String>
    private lateinit var context: Context
    private val starts = mutableListOf<Bundle>()
    private val operations = mutableListOf<Int>()
    private var unbinds = 0
    private var reject = false
    private var hold = false
    private var denyBind = false
    private val main get() = shadowOf(Looper.getMainLooper())

    @Before
    fun setUp() {
        originalAbis = Build.SUPPORTED_64_BIT_ABIS
        ShadowBuild.setSupported64BitAbis(arrayOf("arm64-v8a"))
        val archive = GfVpnBundledSdkArchiveTest.archive(folder.newFile(), 1, 1)
        val remote = Messenger(
            Handler(Looper.getMainLooper()) { request ->
                operations += request.what
                if (request.what == GfVpnProcessService.START) starts += Bundle(request.data)
                if (!hold && request.what != GfVpnProcessService.ABORT) {
                    val response = Message.obtain(null, GfVpnProcessService.RESULT)
                    response.data = Bundle().apply {
                        putInt("requestId", request.arg1)
                        putBoolean("ok", !reject)
                        putString("error", "start: IOException")
                        putInt("port", 1080)
                        putString("username", "user")
                        putString("password", "pass")
                    }
                    request.replyTo.send(response)
                }
                true
            },
        )
        context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun getApplicationContext(): Context = this
            override fun getAssets(): AssetManager = archive

            override fun bindService(intent: Intent, conn: ServiceConnection, flags: Int): Boolean {
                if (denyBind) throw SecurityException("private detail")
                Handler(Looper.getMainLooper()).post {
                    conn.onServiceConnected(ComponentName(this, GfVpnProcessService::class.java), remote.binder)
                }
                return true
            }

            override fun unbindService(conn: ServiceConnection) {
                unbinds++
            }
        }
        context.getSharedPreferences("gfvpn-local", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @After
    fun restoreBuild() {
        ShadowBuild.setSupported64BitAbis(originalAbis)
    }

    @Test
    fun `settings error before SDK startup permits cleanup and a different manual engine`() = runTest {
        val repository = Proxy.newProxyInstance(
            SettingsRepository::class.java.classLoader,
            arrayOf(SettingsRepository::class.java),
        ) { _, method, _ ->
            check(method.name == "getSettings")
            flow<SettingsModel> { throw java.io.IOException() }
        } as SettingsRepository
        val engine = GfVpnEngine(context, repository)
        val manual = object : EnginePlugin by engine {
            override val id = EngineId.WARP
            override suspend fun start(config: EngineConfig, upstream: Upstream) = StartResult.Success(0)
        }
        val chain = ChainOrchestrator(setOf(engine, manual))
        val failed = chain.start(listOf(ChainStep(engine.id, EngineConfig.GfVpn)))
        assertEquals(ChainResult.Failure(0, "gfVPN startup failed: IOException", 0), failed)
        main.idle()
        assertTrue(operations.isEmpty())
        assertTrue(chain.stopForRetry())
        chain.stop()
        assertEquals(ChainResult.Success(0), chain.start(listOf(ChainStep(manual.id, EngineConfig.Warp))))
        assertEquals(listOf(manual), chain.activeEngines())
        chain.stop()
    }

    @Test
    fun `settings timeout and repository failures leave no worker and allow retry`() = runTest {
        var settings = flow<SettingsModel> { kotlinx.coroutines.awaitCancellation() }
        val repository = Proxy.newProxyInstance(
            SettingsRepository::class.java.classLoader,
            arrayOf(SettingsRepository::class.java),
        ) { _, method, _ ->
            check(method.name == "getSettings")
            settings
        } as SettingsRepository
        val engine = GfVpnEngine(context, repository)
        suspend fun expectFailure(detail: String) {
            val result = engine.start(EngineConfig.GfVpn, Upstream.None) as StartResult.Failure
            assertEquals("gfVPN startup failed: $detail", result.reason)
            main.idle()
            assertTrue(starts.isEmpty())
            assertTrue(engine.isStoppedForRetry())
            assertEquals(ProbeResult.Failure("gfVPN not started"), engine.probe())
        }
        val reading = async(start = CoroutineStart.UNDISPATCHED) { engine.start(EngineConfig.GfVpn, Upstream.None) }
        val stopping = async(start = CoroutineStart.UNDISPATCHED) { engine.stop() }
        reading.cancelAndJoin()
        stopping.await()
        main.idle()
        assertTrue(engine.isStoppedForRetry())
        assertTrue(operations.isEmpty())

        expectFailure("gfVPN settings unavailable")
        for (message in listOf(null, "private repository path", "gfVPN: profile unavailable")) {
            settings = flow { throw java.io.IOException(message) }
            expectFailure(if (message?.startsWith("gfVPN:") == true) message else "IOException")
        }
        settings = flowOf(SettingsModel())
        val retry = async(start = CoroutineStart.UNDISPATCHED) { engine.start(EngineConfig.GfVpn, Upstream.None) }
        main.idle()
        assertEquals(StartResult.Success(0), retry.await())
        val stop = async(start = CoroutineStart.UNDISPATCHED) { engine.stop() }
        main.idle()
        stop.await()
        main.idle()
        assertEquals(1, unbinds)
    }

    @Test
    fun `restart releases the old session and keeps client identity and selected options`() = runBlocking {
        val options = GfVpnOptions(transport = "H2", simultaneousConnections = 3)
        val repository = Proxy.newProxyInstance(
            SettingsRepository::class.java.classLoader,
            arrayOf(SettingsRepository::class.java),
        ) { _, method, _ ->
            check(method.name == "getSettings")
            flowOf(SettingsModel(gfVpnOptions = options))
        } as SettingsRepository
        val engine = GfVpnEngine(context, repository)
        assertEquals(EngineConfig.GfVpn, engine.buildManualConfig(null))
        assertEquals(StartResult.Success(0), start(engine))
        assertEquals(ProbeResult.Failure("gfVPN session changed"), engine.probe())
        assertEquals(StartResult.Success(0), start(engine))
        assertEquals(1, unbinds)
        assertEquals(2, starts.size)
        val id = starts.first().getString("clientIdentifier")
        assertFalse(id.isNullOrBlank())
        for (request in starts) {
            assertEquals(id, request.getString("clientIdentifier"))
            assertEquals("RU", request.getString("country"))
            assertEquals(options, GfVpnOptions.decode(request.getString("options")))
        }
        drain { engine.stop() }
        assertEquals(2, unbinds)
        assertEquals(2, operations.count { it == GfVpnProcessService.ABORT })
    }

    @Test
    fun `startup rejection releases binding and permits retry with defaults`() = runBlocking {
        val engine = GfVpnEngine(context)
        reject = true
        val result = start(engine)
        assertTrue((result as StartResult.Failure).reason.startsWith("gfVPN startup failed: "))
        assertEquals(1, unbinds)
        assertEquals(ProbeResult.Failure("gfVPN not started"), engine.probe())
        assertFalse(engine.isStoppedForRetry())
        reject = false
        denyBind = true
        assertTrue(start(engine) is StartResult.Failure)
        assertFalse(engine.isStoppedForRetry())
        denyBind = false
        assertEquals(StartResult.Success(0), start(engine))
        assertEquals(GfVpnOptions.DEFAULT.encode(), starts.last().getString("options"))
        drain { engine.stop() }
        assertEquals(2, unbinds)
    }

    @Test
    fun `binding exception is sanitized and does not leave a session`() = runBlocking {
        denyBind = true
        val engine = GfVpnEngine(context)
        val failure = start(engine) as StartResult.Failure
        assertTrue(failure.reason.startsWith("gfVPN startup failed: "))
        assertFalse(failure.reason.contains("private detail"))
        assertEquals(ProbeResult.Failure("gfVPN not started"), engine.probe())
        assertTrue(starts.isEmpty())
        assertEquals(0, unbinds)
        engine.stop()
        assertTrue(engine.isStoppedForRetry())
    }

    @Test
    fun `cancellation during startup aborts worker and permits a fresh start`() = runBlocking {
        hold = true
        val engine = GfVpnEngine(context)
        val pending = async(start = CoroutineStart.UNDISPATCHED) {
            engine.start(EngineConfig.GfVpn, Upstream.None)
        }
        main.idle()
        assertEquals(1, starts.size)
        pending.cancelAndJoin()
        main.idle()
        assertTrue(pending.isCancelled)
        engine.stop()
        assertFalse(engine.isStoppedForRetry())
        assertEquals(1, unbinds)
        assertEquals(ProbeResult.Failure("gfVPN not started"), engine.probe())
        hold = false
        assertEquals(StartResult.Success(0), start(engine))
        drain { engine.stop() }
        assertEquals(2, unbinds)
    }

    @Test
    @Config(shadows = [GfVpnDescriptorShadow::class])
    fun `successful attachment transfers ownership and publishes connection time`() = runBlocking {
        GfVpnDescriptorShadow.backing = folder.newFile()
        GfVpnDescriptorShadow.adopted = -1
        val engine = GfVpnEngine(context)
        assertEquals(StartResult.Success(0), start(engine))
        assertEquals(TunAttachResult.Success, drain { engine.attachTun(42) })
        assertEquals(42, GfVpnDescriptorShadow.adopted)
        assertTrue(engine.stats().value.connectedSince > 0L)
        drain { engine.stop() }
        assertEquals(0L, engine.stats().value.connectedSince)
    }

    @Test
    @Config(shadows = [GfVpnDescriptorShadow::class])
    fun `failed attachment preserves caller ownership and resets runtime`() = runBlocking {
        GfVpnDescriptorShadow.backing = folder.newFile()
        GfVpnDescriptorShadow.adopted = -1
        val engine = GfVpnEngine(context)
        for (fd in listOf(-1, 42)) {
            reject = false
            assertEquals(StartResult.Success(0), start(engine))
            reject = true
            assertEquals(TunAttachResult.Failure("gfVPN TUN attachment failed"), drain { engine.attachTun(fd) })
            assertEquals(-1, GfVpnDescriptorShadow.adopted)
            assertEquals(ProbeResult.Failure("gfVPN not started"), engine.probe())
        }
        assertEquals(2, unbinds)
    }

    @Test
    @Config(shadows = [GfVpnDescriptorShadow::class])
    fun `cancelled attachment releases binding without taking caller descriptor`() = runBlocking {
        GfVpnDescriptorShadow.backing = folder.newFile()
        GfVpnDescriptorShadow.adopted = -1
        val engine = GfVpnEngine(context)
        assertEquals(StartResult.Success(0), start(engine))
        hold = true
        val pending = async(start = CoroutineStart.UNDISPATCHED) { engine.attachTun(42) }
        main.idle()
        assertTrue(operations.contains(GfVpnProcessService.ATTACH_TUN))
        pending.cancelAndJoin()
        main.idle()
        assertEquals(-1, GfVpnDescriptorShadow.adopted)
        assertEquals(1, unbinds)
        assertEquals(ProbeResult.Failure("gfVPN not started"), engine.probe())
    }

    private suspend fun start(engine: GfVpnEngine) = drain { engine.start(EngineConfig.GfVpn, Upstream.None) }

    private suspend fun <T> drain(block: suspend () -> T): T = coroutineScope {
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
}
