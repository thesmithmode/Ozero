package ru.ozero.enginefptn

import android.util.Base64
import io.mockk.every
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.EnginePlugin
import ru.ozero.enginescore.ExitNodeStrategy
import ru.ozero.enginescore.StartResult
import ru.ozero.enginescore.TunAttachResult
import ru.ozero.enginescore.TunSpec
import ru.ozero.enginescore.Upstream
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FptnEngineTest : FptnEngineTestFixture() {

    @Test
    fun `engine id is FPTN`() {
        assertEquals(EngineId.FPTN, engine.id)
    }

    @Test
    fun `capabilities require server and do not support upstream socks`() {
        val caps = engine.capabilities
        assertEquals(true, caps.requiresServer)
        assertEquals(false, caps.supportsUpstreamSocks)
        assertEquals(true, caps.supportsTcp)
        assertEquals(true, caps.supportsUdp)
    }

    @Test
    fun `stats starts with zero counters`() = runTest {
        val stats = engine.stats().first()

        assertEquals(0L, stats.bytesIn)
        assertEquals(0L, stats.bytesOut)
        assertEquals(0, stats.activeConnections)
    }

    @Test
    fun `tunSpec exposes blocking full tunnel contract`() = runTest {
        val spec = assertIs<TunSpec>(engine.tunSpec())

        assertEquals("FPTN", spec.sessionName)
        assertEquals(1500, spec.mtu)
        assertEquals(true, spec.blocking)
        assertEquals("10.10.0.1", spec.ipv4Address)
        assertEquals("fd00::1", spec.ipv6Address)
        assertEquals(true, spec.routeAllV4)
        assertEquals(true, spec.routeAllV6)
    }

    @Test
    fun `exitNodeStrategy is unavailable before authenticated start`() = runTest {
        val strategy = engine.exitNodeStrategy(0)

        val unavailable = assertIs<ExitNodeStrategy.Unavailable>(strategy)
        assertTrue(unavailable.reason.contains("FPTN"))
    }

    @Test
    fun `exitNodeStrategy omits blank resolved ip after authenticated start`() = runTest {
        engine.setPrivate("_currentServer", server("S1").copy(countryCode = "fr"))
        engine.setPrivate("_currentServerIp", "   ")

        val strategy = assertIs<ExitNodeStrategy.ProviderLabel>(engine.exitNodeStrategy(0))

        assertEquals("FR", strategy.countryCode)
        assertNull(strategy.ip)
    }

    @Test
    fun `exitNodeStrategy with null resolved ip omits ip`() = runTest {
        engine.setPrivate("_currentServer", server("S1").copy(countryCode = "de"))
        engine.setPrivate("_currentServerIp", null)

        val strategy = assertIs<ExitNodeStrategy.ProviderLabel>(engine.exitNodeStrategy(0))

        assertEquals("DE", strategy.countryCode)
        assertNull(strategy.ip)
    }

    @Test
    fun `attachTun fails before start`() = runTest {
        val result = engine.attachTun(42)

        val failure = assertIs<TunAttachResult.Failure>(result)
        assertTrue(failure.reason.contains("not started", ignoreCase = true))
    }

    @Test
    fun `awaitReady times out before attachTun creates native handle`() = runTest {
        val result = engine.awaitReady()

        val timeout = assertIs<EnginePlugin.ReadyResult.Timeout>(result)
        assertTrue(timeout.reason.contains("handle", ignoreCase = true))
    }

    @Test
    fun `start with wrong config type returns failure`() = runTest {
        val result = engine.start(EngineConfig.ByeDpi(), Upstream.None)
        assertIs<StartResult.Failure>(result)
    }

    @Test
    fun `tunSpec routes IPv6 when IPv6 family is enabled`() = runTest {
        val spec = engine.tunSpec()

        assertEquals(true, spec.allowFamilyV6)
        assertNotNull(spec.ipv6Address)
        assertEquals(true, spec.routeAllV6)
    }

    @Test
    fun `start with blank token returns failure`() = runTest {
        val result = engine.start(EngineConfig.Fptn(token = ""), Upstream.None)
        val failure = assertIs<StartResult.Failure>(result)
        assertEquals(true, failure.reason.contains("token", ignoreCase = true))
    }

    @Test
    fun `start with whitespace-only token returns failure`() = runTest {
        val result = engine.start(EngineConfig.Fptn(token = "   "), Upstream.None)
        assertIs<StartResult.Failure>(result)
    }

    @Test
    fun `start with unknown token prefix returns failure`() = runTest {
        val result = engine.start(EngineConfig.Fptn(token = "notfptn:abc"), Upstream.None)
        val failure = assertIs<StartResult.Failure>(result)
        assertEquals(FptnEngine.FPTN_INVALID_TOKEN, failure.reason)
    }

    @Test
    fun `start with malformed base64 returns failure`() = runTest {
        every { Base64.decode(any<String>(), any<Int>()) } throws IllegalArgumentException("bad")
        val result = engine.start(EngineConfig.Fptn(token = "fptn:!!!"), Upstream.None)
        val failure = assertIs<StartResult.Failure>(result)
        assertEquals(FptnEngine.FPTN_INVALID_TOKEN, failure.reason)
    }

    @Test
    fun `start with empty server token returns invalid token before native load`() = runTest {
        val token = java.util.Base64.getEncoder().encodeToString(
            """{"version":1,"username":"u","password":"p","servers":[]}""".toByteArray(),
        )

        val result = engine.start(EngineConfig.Fptn(token = "fptn:$token"), Upstream.None)

        val failure = assertIs<StartResult.Failure>(result)
        assertEquals(FptnEngine.FPTN_INVALID_TOKEN, failure.reason)
    }

    @Test
    fun `start manual selected server absent returns no server failure before native load`() = runTest {
        val result = engine.start(
            EngineConfig.Fptn(
                token = "fptn:${validTokenB64()}",
                autoSelect = false,
                selectedServerName = "Missing",
            ),
            Upstream.None,
        )

        val failure = assertIs<StartResult.Failure>(result)
        assertEquals(FptnEngine.FPTN_NO_SERVER_AVAILABLE, failure.reason)
    }

}
