package ru.ozero.enginesingbox

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.ExitNodeStrategy
import ru.ozero.enginescore.ProbeResult
import ru.ozero.enginescore.TunSpec
import java.net.ServerSocket
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class SingboxEngineProbeTest {

    @Test
    fun `probe fails when process is not connected`() = runTest {
        val engine = buildEngine()

        val result = engine.probe()

        val failure = assertIs<ProbeResult.Failure>(result)
        assertTrue(failure.reason.contains("not connected"))
    }

    @Test
    fun `stats maps process counters to EngineStats`() = runTest {
        val engine = buildEngine()
        val process = mockk<ISingboxEngineProcess>()
        every { process.stats } returns SingboxStats(
            available = true,
            txTotal = 123L,
            rxTotal = 456L,
            activeConnections = 7,
        )
        engine.setPrivateField("proxy", process)

        val stats = withTimeout(1_000L) { engine.stats().first() }

        assertEquals(456L, stats.bytesIn)
        assertEquals(123L, stats.bytesOut)
        assertEquals(7, stats.activeConnections)
    }

    @Test
    fun `probe fails when active socks port is absent`() = runTest {
        val engine = buildEngine()
        val process = mockk<ISingboxEngineProcess>()
        every { process.runtimeRunning() } returns true
        engine.setPrivateField("proxy", process)
        engine.setPrivateField("activeSocksPort", 0)

        val result = engine.probe()

        val failure = assertIs<ProbeResult.Failure>(result)
        assertTrue(failure.reason.contains("not active"))
    }

    @Test
    fun `probe clears runtime state when runtimeRunning throws`() = runTest {
        val engine = buildEngine()
        val process = mockk<ISingboxEngineProcess>()
        every { process.runtimeRunning() } throws IllegalStateException("binder died")
        engine.setPrivateField("proxy", process)
        engine.setPrivateField("activeSocksPort", 49408)

        val result = engine.probe()

        val failure = assertIs<ProbeResult.Failure>(result)
        assertTrue(failure.reason.contains("health check failed"))
        assertEquals(0, engine.privateIntField("activeSocksPort"))
    }

    @Test
    fun `probe clears runtime state when runtime is stopped`() = runTest {
        val engine = buildEngine()
        val process = mockk<ISingboxEngineProcess>()
        every { process.runtimeRunning() } returns false
        engine.setPrivateField("proxy", process)
        engine.setPrivateField("activeSocksPort", 49408)

        val result = engine.probe()

        val failure = assertIs<ProbeResult.Failure>(result)
        assertTrue(failure.reason.contains("not running"))
        assertEquals(0, engine.privateIntField("activeSocksPort"))
    }

    @Test
    fun `probe succeeds when runtime and routed probe are healthy`() = runTest {
        val engine = buildEngine()
        val process = mockk<ISingboxEngineProcess>()
        every { process.runtimeRunning() } returns true
        engine.setPrivateField("proxy", process)
        openLocalSocksListener().use { listener ->
            engine.routedProbe = SingboxRoutedProbe { socksPort ->
                assertEquals(listener.localPort, socksPort)
                17L
            }
            engine.setPrivateField("activeSocksPort", listener.localPort)

            val result = engine.probe()

            val success = assertIs<ProbeResult.Success>(result)
            assertEquals(17L, success.latencyMs)
            assertEquals(listener.localPort, engine.privateIntField("activeSocksPort"))
        }
    }

    @Test
    fun `probe rejects running runtime when routed probe fails and keeps active port`() = runTest {
        val engine = buildEngine()
        engine.routedProbe = object : SingboxRoutedProbe {
            override suspend fun probeLatencyMs(socksPort: Int): Long = SingboxHttp204RoutedProbe.LATENCY_FAILED
            override suspend fun probe(socksPort: Int): RoutedProbeResult =
                RoutedProbeResult.Failure(RoutedProbeResult.Reason.DNS)
        }
        val process = mockk<ISingboxEngineProcess>()
        every { process.runtimeRunning() } returns true
        engine.setPrivateField("proxy", process)
        openLocalSocksListener().use { listener ->
            engine.setPrivateField("activeSocksPort", listener.localPort)

            val result = engine.probe()

            assertTrue(result is ProbeResult.Failure)
            assertTrue(result.reason.contains("DNS"))
            assertEquals(listener.localPort, engine.privateIntField("activeSocksPort"))
        }
    }

    @Test
    fun `exitNodeStrategy returns socks only when active port exists`() = runTest {
        val engine = buildEngine()
        assertIs<ExitNodeStrategy.Unavailable>(engine.exitNodeStrategy(0))

        engine.setPrivateField("activeSocksPort", 49408)

        val strategy = assertIs<ExitNodeStrategy.ViaSocks>(engine.exitNodeStrategy(0))
        assertEquals("127.0.0.1", strategy.host)
        assertEquals(49408, strategy.port)
    }

    @Test
    fun `tunSpec exposes singbox tun contract`() = runTest {
        val spec = buildEngine().tunSpec()

        assertIs<TunSpec>(spec)
        assertEquals("Sing-box", spec.sessionName)
        assertEquals(9000, spec.mtu)
        assertEquals(false, spec.blocking)
        assertEquals(true, spec.allowFamilyV4)
        assertEquals(false, spec.allowFamilyV6)
        assertEquals(true, spec.routeAllV4)
        assertEquals(false, spec.routeAllV6)
        assertEquals(null, spec.ipv6Address)
    }

    @Test
    fun `probe clears stale port when socks5 listener is unavailable`() = runTest {
        val engine = buildEngine()
        val process = mockk<ISingboxEngineProcess>()
        every { process.runtimeRunning() } returns true
        engine.setPrivateField("proxy", process)
        val closedPort = ServerSocket(0).use { it.localPort }
        engine.setPrivateField("activeSocksPort", closedPort)

        val result = engine.probe()

        val failure = assertIs<ProbeResult.Failure>(result)
        assertTrue(failure.reason.contains("SOCKS5 listener"))
        assertEquals(0, engine.privateIntField("activeSocksPort"))
    }

    @Test
    fun `probe reports each routed failure without leaking remote details or dropping ownership`() = runTest {
        val reasons = mapOf(
            RoutedProbeResult.Reason.DNS to "outbound DNS failed",
            RoutedProbeResult.Reason.CONNECT to "outbound connect failed",
            RoutedProbeResult.Reason.TLS_CERTIFICATE to "TLS certificate verification failed",
            RoutedProbeResult.Reason.TLS_HANDSHAKE to "TLS handshake failed",
            RoutedProbeResult.Reason.TLS to "outbound TLS failed",
            RoutedProbeResult.Reason.REMOTE_CLOSED to "outbound closed by remote",
            RoutedProbeResult.Reason.TIMEOUT to "outbound timed out",
            RoutedProbeResult.Reason.SOCKS_REPLY to "SOCKS proxy rejected outbound",
            RoutedProbeResult.Reason.UNEXPECTED_RESPONSE to "connectivity endpoint returned unexpected response",
            RoutedProbeResult.Reason.IO to "outbound I/O failed",
            RoutedProbeResult.Reason.SOCKS_NOT_READY to "SOCKS5 listener is not ready",
        )
        val monitored = buildEngine()
        val process = mockk<ISingboxEngineProcess>()
        every { process.runtimeRunning() } returns true
        monitored.setPrivateField("proxy", process)
        val routed = mockk<SingboxRoutedProbe>()
        monitored.routedProbe = routed
        openLocalSocksListener().use { listener ->
            monitored.setPrivateField("activeSocksPort", listener.localPort)
            for ((reason, message) in reasons) {
                coEvery { routed.probe(listener.localPort) } returns RoutedProbeResult.Failure(reason, "sensitive")
                val failure = assertIs<ProbeResult.Failure>(monitored.probe())
                assertEquals("sing-box $message", failure.reason)
                assertEquals(ProbeResult.Failure.Code.ROUTED_PROBE_FAILED, failure.code)
            }
            coEvery { routed.probe(listener.localPort) } returns RoutedProbeResult.Success(12L)
            assertEquals(ProbeResult.Success(12L), monitored.probe())
            assertEquals(listener.localPort, monitored.privateIntField("activeSocksPort"))
        }
    }
}
