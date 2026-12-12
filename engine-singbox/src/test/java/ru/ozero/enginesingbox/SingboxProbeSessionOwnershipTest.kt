package ru.ozero.enginesingbox

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.unmockkConstructor
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.ExitNodeStrategy
import ru.ozero.enginescore.ProbeResult
import ru.ozero.enginescore.StartResult
import ru.ozero.enginescore.Upstream
import ru.ozero.singboxfmt.KryoSerializer
import ru.ozero.singboxfmt.VLESSBean

class SingboxProbeSessionOwnershipTest {
    private val context = mockk<Context>(relaxed = true)
    private val process = mockk<ISingboxEngineProcess>(relaxed = true)
    private val binder = mockk<IBinder>(relaxed = true)
    private val component = mockk<ComponentName>()
    private val owners = mutableListOf<Long>()
    private val stopped = mutableListOf<Long>()
    private val engine by lazy { SingboxEngine(context, mockk(), mockk(), mockk()) }
    private val config = EngineConfig.Singbox(
        KryoSerializer.serialize(
            VLESSBean().apply {
                uuid = "12345678-1234-1234-1234-123456789abc"
                serverAddress = "node.example"
                serverPort = 443
                type = "tcp"
                security = "none"
            },
        ),
        SingboxEngine.PROTOCOL_VLESS,
        proxyMode = true,
    )

    init {
        every { binder.queryLocalInterface(any()) } returns process
        every { context.bindService(any<Intent>(), any<ServiceConnection>(), any<Int>()) } answers {
            secondArg<ServiceConnection>().onServiceConnected(component, binder)
            true
        }
        every { process.startProxyMode(capture(owners), any(), any()) } returns Unit
        every { process.stopAndWait(capture(stopped), any()) } returns true
    }

    @Test
    fun `a stopped runtime reply cannot clear a replacement on the same binder and recycled port`() {
        raceProbe(recyclePort = true) { false }
    }

    @Test
    fun `a late health IPC exception cannot invalidate the next session`() {
        raceProbe(recyclePort = false) { throw IOException("old process disconnected") }
    }

    @Test
    fun `a late positive health reply cannot continue probing the replacement`() {
        raceProbe(recyclePort = false) { true }
    }

    @Test
    fun `a late SOCKS refusal preserves the replacement listener`() {
        raceSocketCheck(inRoute = false, listenerReady = false)
    }

    @Test
    fun `a late successful handshake cannot start a routed check on the new runtime`() {
        raceSocketCheck(inRoute = false, listenerReady = true)
    }

    @Test
    fun `a routed success from a retired session is discarded`() {
        raceSocketCheck(inRoute = true, listenerReady = true)
    }

    private fun raceSocketCheck(inRoute: Boolean, listenerReady: Boolean) = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val routes = mutableListOf<Int>()
        every { process.runtimeRunning() } returns true
        mockkConstructor(SingboxLocalSocksReadiness::class)
        try {
            coEvery { anyConstructed<SingboxLocalSocksReadiness>().handshake(any()) } coAnswers {
                if (!inRoute) {
                    entered.complete(Unit)
                    release.await()
                }
                listenerReady
            }
            engine.routedProbe = SingboxRoutedProbe { port ->
                routes += port
                entered.complete(Unit)
                release.await()
                123L
            }
            val first = start()
            val oldProbe = async { engine.probe() }
            withTimeout(10_000) { entered.await() }
            engine.stop()
            val replacement = start()
            release.complete(Unit)
            assertEquals("stale sing-box probe", assertIs<ProbeResult.Failure>(oldProbe.await()).reason)
            assertEquals(if (inRoute) listOf(first) else emptyList(), routes)
            assertEquals(ExitNodeStrategy.ViaSocks("127.0.0.1", replacement), engine.exitNodeStrategy(0))
            assertEquals(owners.dropLast(1), stopped)
        } finally {
            release.complete(Unit)
            unmockkConstructor(SingboxLocalSocksReadiness::class)
            engine.stop()
        }
        assertEquals(owners, stopped)
    }

    private fun raceProbe(recyclePort: Boolean, oldReply: () -> Boolean) = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        every { process.runtimeRunning() } answers {
            if (calls.incrementAndGet() == 2) {
                entered.countDown()
                check(release.await(45, TimeUnit.SECONDS))
                oldReply()
            } else {
                true
            }
        }
        try {
            val first = start()
            val oldProbe = async(Dispatchers.IO) { engine.probe() }
            assertTrue(entered.await(10, TimeUnit.SECONDS))
            engine.stop()
            // Exercise the real round-robin allocator without modifying its shared counter.
            if (recyclePort) {
                repeat(255) {
                    start()
                    engine.stop()
                }
            }
            val replacement = start()
            if (recyclePort) assertEquals(first, replacement)
            val strategy = ExitNodeStrategy.ViaSocks("127.0.0.1", replacement)
            assertEquals(strategy, engine.exitNodeStrategy(0))
            release.countDown()
            val failure = assertIs<ProbeResult.Failure>(oldProbe.await())
            assertEquals("stale sing-box probe", failure.reason)
            assertEquals(strategy, engine.exitNodeStrategy(0))
            assertEquals(owners.dropLast(1), stopped)
        } finally {
            release.countDown()
            engine.stop()
        }
        assertEquals(owners, stopped)
    }

    private suspend fun start() = assertIs<StartResult.Success>(engine.start(config, Upstream.None)).socksPort
}
