package ru.ozero.enginesingbox

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.ParcelFileDescriptor
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.EnginePlugin
import ru.ozero.enginescore.StartResult
import ru.ozero.enginescore.TunAttachResult
import ru.ozero.enginescore.Upstream
import java.net.ServerSocket
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class SingboxEngineReadyTest {

    @Test
    fun `awaitReady accepts local SOCKS when external probe is unavailable`() = runTest {
        mockkStatic(ParcelFileDescriptor::class)
        try {
            val engine = buildEngine()
            var calls = 0
            engine.routedProbe = SingboxRoutedProbe {
                calls++
                SingboxHttp204RoutedProbe.LATENCY_FAILED
            }
            val process = mockk<ISingboxEngineProcess>()
            val transportPfd = mockk<ParcelFileDescriptor>(relaxed = true)
            val rawOwner = mockk<ParcelFileDescriptor>(relaxed = true)
            every { ParcelFileDescriptor.fromFd(42) } returns transportPfd
            every { ParcelFileDescriptor.adoptFd(42) } returns rawOwner
            every { process.startWithConfig(any(), transportPfd, any(), any()) } returns Unit
            every { process.runtimeRunning() } returns true
            engine.setPrivateField("proxy", process)
            engine.setPrivateField("pendingConfig", "{}")
            engine.setPrivateField("pendingSocksPort", 49408)
            engine.setPrivateField("pendingTunAutoSelect", true)

            val result = engine.attachTun(42)
            openLocalSocksListener().use { listener ->
                engine.setPrivateField("activeSocksPort", listener.localPort)

                val ready = engine.awaitReady()

                assertIs<EnginePlugin.ReadyResult.Ready>(ready)
                assertEquals(listener.localPort, engine.privateIntField("activeSocksPort"))
            }

            assertIs<TunAttachResult.Success>(result)
            assertEquals(0, calls)
            assertEquals(null, engine.privateField("pendingConfig"))
            assertEquals(0, engine.privateIntField("pendingSocksPort"))
            assertEquals(true, engine.privateBooleanField("activeTunAutoSelect"))
            verify(exactly = 0) { process.stopAndWait(any(), any()) }
        } finally {
            unmockkStatic(ParcelFileDescriptor::class)
        }
    }

    @Test
    fun `proxy owner replaced before publication rolls back only the attempted owner`() = runTest {
        val engine = buildEngine()
        val process = mockk<ISingboxEngineProcess>()
        val attempted = slot<Long>()
        val stopped = mutableListOf<Long>()
        every { process.startProxyMode(capture(attempted), any(), any()) } returns Unit
        every { process.stopAndWait(capture(stopped), any()) } returns true
        every { process.runtimeRunning() } answers {
            engine.setPrivateField("runtimeOwnerId", attempted.captured xor 1L)
            true
        }
        engine.setPrivateField("proxy", process)
        val config = EngineConfig.Singbox(
            beanBlob = makeVlessBlob(),
            protocolType = SingboxEngine.PROTOCOL_VLESS,
            proxyMode = true,
        )

        val result = engine.start(config, Upstream.None)

        assertEquals(StartResult.Failure("stale sing-box proxy start"), result)
        assertEquals(0, engine.privateIntField("activeSocksPort"))
        assertEquals(listOf(attempted.captured), stopped)
        assertEquals(attempted.captured xor 1L, engine.privateField("runtimeOwnerId"))
        engine.stop()
        assertEquals(listOf(attempted.captured, attempted.captured xor 1L), stopped)
    }

    @Test
    fun `partial death registration is discarded without unlinking an unrelated recipient`() = runTest {
        val engine = buildEngine()
        val binder = mockk<IBinder>(relaxed = true)
        val recipient = mockk<IBinder.DeathRecipient>()
        engine.setPrivateField("engineBinder", binder)
        engine.stop()
        assertEquals(null, engine.privateField("engineBinder"))
        assertEquals(null, engine.privateField("deathRecipient"))
        engine.setPrivateField("deathRecipient", recipient)
        engine.stop()
        assertEquals(null, engine.privateField("engineBinder"))
        assertEquals(null, engine.privateField("deathRecipient"))
        verify(exactly = 0) { binder.unlinkToDeath(any(), any()) }
    }

    @Test
    fun `proxy mode publishes socks port without warmup routed probe`() = runTest {
        val engine = buildEngine()
        var probeCalls = 0
        engine.routedProbe = SingboxRoutedProbe {
            probeCalls++
            SingboxHttp204RoutedProbe.LATENCY_FAILED
        }
        val process = mockk<ISingboxEngineProcess>()
        every { process.startProxyMode(any(), any(), any()) } returns Unit
        every { process.runtimeRunning() } returns true
        engine.setPrivateField("proxy", process)

        val result = engine.start(
            EngineConfig.Singbox(
                beanBlob = makeVlessBlob(),
                protocolType = SingboxEngine.PROTOCOL_VLESS,
                proxyMode = true,
            ),
            Upstream.None,
        )

        val success = assertIs<StartResult.Success>(result)
        assertTrue(success.socksPort > 0)
        assertEquals(0, probeCalls)
        assertEquals(success.socksPort, engine.privateIntField("activeSocksPort"))
    }

    @Test
    fun `proxy mode keeps runtime when routed probes are unavailable after runtime starts`() = runTest {
        val engine = buildEngine()
        engine.routedProbe = SingboxRoutedProbe { SingboxHttp204RoutedProbe.LATENCY_FAILED }
        val process = mockk<ISingboxEngineProcess>()
        every { process.startProxyMode(any(), any(), any()) } returns Unit
        every { process.runtimeRunning() } returns true
        every { process.stopAndWait(any(), 3_000L) } returns true
        engine.setPrivateField("proxy", process)

        val result = engine.start(
            EngineConfig.Singbox(
                beanBlob = makeVlessBlob(),
                protocolType = SingboxEngine.PROTOCOL_VLESS,
                proxyMode = true,
            ),
            Upstream.None,
        )

        val success = assertIs<StartResult.Success>(result)
        assertTrue(success.socksPort > 0)
        verify(exactly = 0) { process.stopAndWait(any(), 3_000L) }
        assertEquals(success.socksPort, engine.privateIntField("activeSocksPort"))
    }

    @Test
    fun `proxy mode succeeds when routed probe succeeds after runtime starts`() = runTest {
        val engine = buildEngine()
        engine.routedProbe = SingboxRoutedProbe { 9L }
        val process = mockk<ISingboxEngineProcess>()
        every { process.startProxyMode(any(), any(), any()) } returns Unit
        every { process.runtimeRunning() } returns true
        engine.setPrivateField("proxy", process)

        val result = engine.start(
            EngineConfig.Singbox(
                beanBlob = makeVlessBlob(),
                protocolType = SingboxEngine.PROTOCOL_VLESS,
                proxyMode = true,
            ),
            Upstream.None,
        )

        val success = assertIs<StartResult.Success>(result)
        assertTrue(success.socksPort > 0)
        assertEquals(success.socksPort, engine.privateIntField("activeSocksPort"))
        verify(exactly = 0) { process.stopAndWait(any(), any()) }
    }

    @Test
    fun `awaitReady does not depend on routed TLS endpoint after local SOCKS handshake`() = runTest {
        val engine = buildEngine()
        var routedProbeCalls = 0
        engine.routedProbe = object : SingboxRoutedProbe {
            override suspend fun probeLatencyMs(socksPort: Int): Long {
                routedProbeCalls++
                return SingboxHttp204RoutedProbe.LATENCY_FAILED
            }

            override suspend fun probe(socksPort: Int): RoutedProbeResult {
                routedProbeCalls++
                return RoutedProbeResult.Failure(RoutedProbeResult.Reason.TLS)
            }
        }
        val process = mockk<ISingboxEngineProcess>()
        every { process.runtimeRunning() } returns true
        engine.setPrivateField("proxy", process)
        openLocalSocksListener().use { listener ->
            engine.setPrivateField("activeSocksPort", listener.localPort)

            val result = engine.awaitReady()

            assertIs<EnginePlugin.ReadyResult.Ready>(result)
            assertEquals(0, routedProbeCalls)
            assertEquals(listener.localPort, engine.privateIntField("activeSocksPort"))
        }
    }

    @Test
    fun `awaitReady does not call routed probe when socks5 handshake fails`() = runTest {
        val engine = buildEngine()
        var calls = 0
        engine.routedProbe = SingboxRoutedProbe {
            calls++
            24L
        }
        val process = mockk<ISingboxEngineProcess>()
        every { process.runtimeRunning() } returns true
        engine.setPrivateField("proxy", process)
        openInvalidLocalListener().use { listener ->
            engine.setPrivateField("activeSocksPort", listener.localPort)

            val result = engine.awaitReady()

            assertIs<EnginePlugin.ReadyResult.Timeout>(result)
            assertEquals(0, calls)
            assertEquals(listener.localPort, engine.privateIntField("activeSocksPort"))
        }
    }

    @Test
    fun `awaitReady preserves runtime state after invalid local socks response`() = runTest {
        val engine = buildEngine()
        val process = mockk<ISingboxEngineProcess>()
        every { process.runtimeRunning() } returns true
        engine.setPrivateField("proxy", process)
        openInvalidLocalListener().use { listener ->
            engine.setPrivateField("activeSocksPort", listener.localPort)

            val result = engine.awaitReady()

            val failure = assertIs<EnginePlugin.ReadyResult.Timeout>(result)
            assertTrue(failure.reason.contains("SOCKS5 listener"))
            assertEquals(listener.localPort, engine.privateIntField("activeSocksPort"))
        }
    }

    @Test
    fun `awaitReady preserves runtime state after closed socks port`() = runTest {
        val engine = buildEngine()
        val process = mockk<ISingboxEngineProcess>()
        every { process.runtimeRunning() } returns true
        engine.setPrivateField("proxy", process)
        val closedPort = ServerSocket(0).use { it.localPort }
        engine.setPrivateField("activeSocksPort", closedPort)

        val result = engine.awaitReady()

        assertIs<EnginePlugin.ReadyResult.Timeout>(result)
        assertEquals(closedPort, engine.privateIntField("activeSocksPort"))
    }

    @Test
    fun `service lifecycle ignores duplicate and stale callbacks after disconnection`() = runTest {
        listOf("death", "disconnect", "binding").forEach { event ->
            val context = mockk<Context>(relaxed = true)
            val process = mockk<ISingboxEngineProcess>(relaxed = true)
            val binder = mockk<IBinder>(relaxed = true)
            val recipient = slot<IBinder.DeathRecipient>()
            val connections = mutableListOf<ServiceConnection>()
            val component = mockk<ComponentName>()
            every { binder.queryLocalInterface(any()) } returns process
            every { binder.linkToDeath(capture(recipient), 0) } returns Unit
            every { process.processId() } returns 123
            every { context.bindService(any<Intent>(), any<ServiceConnection>(), any<Int>()) } answers {
                val connection = secondArg<ServiceConnection>()
                connections.add(connection)
                connection.onServiceConnected(component, binder)
                true
            }
            var deaths = 0
            val engine = SingboxEngine(context, fakeDataStore(), fakeProfileDao(), fakeProxyChainDao()) {
                deaths++
                error("observer unavailable")
            }
            val config = EngineConfig.Singbox(beanBlob = makeVlessBlob(), protocolType = SingboxEngine.PROTOCOL_VLESS)
            assertIs<StartResult.Success>(engine.start(config, Upstream.None))
            val old = connections.single()
            val oldRecipient = recipient.captured

            when (event) {
                "death" -> oldRecipient.binderDied()
                "disconnect" -> old.onServiceDisconnected(component)
                else -> old.onBindingDied(component)
            }

            assertEquals(1, deaths)
            assertEquals(null, engine.privateField("pendingConfig"))
            assertEquals(null, engine.privateField("proxy"))
            assertEquals(0, engine.privateIntField("pendingSocksPort"))
            verify(exactly = 1) { context.unbindService(old) }
            assertIs<StartResult.Success>(engine.start(config, Upstream.None))
            oldRecipient.binderDied()
            old.onBindingDied(component)
            old.onServiceDisconnected(component)
            old.onServiceConnected(component, mockk())
            assertEquals(1, deaths)
            assertTrue(engine.privateField("proxy") === process)
            assertTrue(engine.privateIntField("pendingSocksPort") > 0)

            val current = recipient.captured
            engine.stop()
            current.binderDied()
            assertEquals(1, deaths)
            verify(exactly = 1) { binder.unlinkToDeath(current, 0) }
            verify(exactly = 1) { context.unbindService(connections.last()) }
        }
    }

    @Test
    fun `failed death registration cannot publish a disconnected process`() = runTest {
        val context = mockk<Context>(relaxed = true)
        val binder = mockk<IBinder>()
        val process = mockk<ISingboxEngineProcess>()
        every { process.processId() } throws IllegalStateException("unavailable")
        every { binder.queryLocalInterface(any()) } returns process
        every { binder.linkToDeath(any(), 0) } throws IllegalStateException("gone")
        every { context.bindService(any<Intent>(), any<ServiceConnection>(), any<Int>()) } answers {
            secondArg<ServiceConnection>().onServiceConnected(mockk(), binder)
            true
        }
        var deaths = 0
        val engine = SingboxEngine(context, fakeDataStore(), fakeProfileDao(), fakeProxyChainDao()) { deaths++ }

        val result = engine.start(
            EngineConfig.Singbox(beanBlob = makeVlessBlob(), protocolType = SingboxEngine.PROTOCOL_VLESS),
            Upstream.None,
        )

        assertTrue(assertIs<StartResult.Failure>(result).reason.contains("proxy null"))
        assertEquals(1, deaths)
        assertEquals(null, engine.privateField("serviceConn"))
        assertEquals(null, engine.privateField("pendingConfig"))
        assertIs<EnginePlugin.ReadyResult.Timeout>(engine.awaitReady())
    }
}
