package ru.ozero.engineurnetwork

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.engineurnetwork.auth.ClientJwtResult
import ru.ozero.engineurnetwork.auth.GuestJwtResult
import ru.ozero.engineurnetwork.auth.UrnetworkAuthService
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.ExitNodeStrategy
import ru.ozero.enginescore.StartResult
import ru.ozero.enginescore.Upstream
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EngineUrnetworkContractTest {

    @Test
    fun `id равен URNETWORK`() {
        val (e, _, _) = urnetworkContractEngine()
        assertEquals(EngineId.URNETWORK, e.id)
    }

    @Test
    fun `start без override вызывает bridge с PRESET_WALLET`() = runTest {
        val (e, bridge, _) = urnetworkContractEngine(byJwt = "j", byClientJwt = "cj")
        val result = e.start(urnetworkContractBaseConfig, Upstream.None)
        assertIs<StartResult.Success>(result)
        assertEquals(UrnetworkDefaults.PRESET_WALLET, bridge.lastWallet)
        assertEquals(1, bridge.startCalls)
    }

    @Test
    fun `start с override вызывает bridge с override адресом`() = runTest {
        val custom = "AAAAbbbbCCCCdddd1111222233334444555566667777"
        val (e, bridge, _) = urnetworkContractEngine(override = custom, byJwt = "j", byClientJwt = "cj")
        val result = e.start(urnetworkContractBaseConfig, Upstream.None)
        assertIs<StartResult.Success>(result)
        assertEquals(custom, bridge.lastWallet)
    }

    @Test
    fun `stop вызывает bridge_stop`() = runTest {
        val (e, bridge, _) = urnetworkContractEngine(byJwt = "j", byClientJwt = "cj")
        e.start(urnetworkContractBaseConfig, Upstream.None)
        e.stop()
        assertEquals(1, bridge.stopCalls)
    }

    @Test
    fun `failed bridge пробрасывается как StartResult_Failure`() = runTest {
        val bridge = FakeUrnetworkSdkBridge(
            startResult = UrnetworkSdkBridge.StartResult.Failed("AAR not built"),
        )
        val (e, _, _) = urnetworkContractEngine(byJwt = "j", byClientJwt = "cj", bridge = bridge)
        val result = e.start(urnetworkContractBaseConfig, Upstream.None)
        val failure = assertIs<StartResult.Failure>(result)
        assertTrue(failure.reason.contains("AAR not built"))
    }

    @Test
    fun `start читает byClientJwt из store и пробрасывает в bridge`() = runTest {
        val cjwt = "client.eyJabc.def.ghi"
        val (e, bridge, _) = urnetworkContractEngine(byJwt = "j", byClientJwt = cjwt)
        e.start(urnetworkContractBaseConfig, Upstream.None)
        assertEquals(cjwt, bridge.lastByClientJwt)
        assertEquals(1, bridge.startCalls)
    }

    @Test
    fun `start без byJwt — auto-acquire guest+client JWT и persist оба`() = runTest {
        val auth = FakeAuthService(jwt = "guest.tok.42", clientJwt = "client.tok.42")
        val (e, bridge, store) = urnetworkContractEngine(byJwt = null, byClientJwt = null, authService = auth)
        val r = e.start(urnetworkContractBaseConfig, Upstream.None)
        assertIs<StartResult.Success>(r)
        assertEquals(1, auth.acquireGuestCalls)
        assertEquals(1, auth.acquireClientCalls)
        assertEquals("guest.tok.42", store.snapshot.byJwt)
        assertEquals("client.tok.42", store.snapshot.byClientJwt)
        assertEquals("client.tok.42", bridge.lastByClientJwt)
        assertEquals("guest.tok.42", auth.acquireClientByJwt)
        assertEquals(1, bridge.startCalls)
    }

    @Test
    fun `start guest auth fail — Failure без вызова bridge или client jwt`() = runTest {
        val auth = FakeAuthService(guestError = "no internet")
        val (e, bridge, store) = urnetworkContractEngine(byJwt = null, authService = auth)
        val r = e.start(urnetworkContractBaseConfig, Upstream.None)
        val f = assertIs<StartResult.Failure>(r)
        assertTrue(f.reason.contains("guest", ignoreCase = true))
        assertEquals(0, bridge.startCalls)
        assertEquals(0, auth.acquireClientCalls)
        assertNull(store.snapshot.byJwt)
        assertNull(store.snapshot.byClientJwt)
    }

    @Test
    fun `start client auth fail — Failure без вызова bridge`() = runTest {
        val auth = FakeAuthService(jwt = "g", clientError = "server error")
        val (e, bridge, store) = urnetworkContractEngine(byJwt = null, byClientJwt = null, authService = auth)
        val r = e.start(urnetworkContractBaseConfig, Upstream.None)
        val f = assertIs<StartResult.Failure>(r)
        assertTrue(f.reason.contains("client", ignoreCase = true))
        assertEquals(0, bridge.startCalls)
        assertNotNull(store.snapshot.byJwt)
        assertNull(store.snapshot.byClientJwt)
    }

    @Test
    fun `start с сохранёнными jwt не вызывает auth повторно`() = runTest {
        val auth = FakeAuthService(jwt = "should-not-use", clientJwt = "should-not-use")
        val (e, bridge, _) = urnetworkContractEngine(
            byJwt = "existing.jwt", byClientJwt = "existing.cjwt", authService = auth,
        )
        e.start(urnetworkContractBaseConfig, Upstream.None)
        assertEquals(0, auth.acquireGuestCalls)
        assertEquals(0, auth.acquireClientCalls)
        assertEquals("existing.cjwt", bridge.lastByClientJwt)
    }

    @Test
    fun `EngineUrnetwork is TunFdAcceptor`() {
        val (e, _, _) = urnetworkContractEngine()
        assertTrue(e is ru.ozero.enginescore.TunFdAcceptor)
    }

    @Test
    fun `attachTun проксирует в bridge с тем же fd`() = runTest {
        val (e, bridge, _) = urnetworkContractEngine(byJwt = "j", byClientJwt = "cj")
        e.start(urnetworkContractBaseConfig, Upstream.None)
        val acceptor = e as ru.ozero.enginescore.TunFdAcceptor
        val r = acceptor.attachTun(42)
        assertIs<ru.ozero.enginescore.TunAttachResult.Success>(r)
        assertEquals(1, bridge.attachTunCalls)
        assertEquals(42, bridge.lastAttachFd)
    }

    @Test
    fun `start требует Upstream_None как и ByeDpi`() = runTest {
        val (e, _, _) = urnetworkContractEngine()
        runCatching {
            e.start(urnetworkContractBaseConfig, Upstream.Socks5("127.0.0.1", 1080))
        }.fold(
            onSuccess = { result ->
                val failure = assertIs<StartResult.Failure>(result)
                assertTrue(failure.reason.contains("upstream", ignoreCase = true))
            },
            onFailure = {
                assertTrue(it is IllegalArgumentException)
            },
        )
    }

    @Test
    fun `start требует EngineConfig_Urnetwork`() = runTest {
        val (e, _, _) = urnetworkContractEngine()
        val wrongConfig = EngineConfig.ByeDpi(args = "", socksPort = 1080)
        val ex = runCatching { e.start(wrongConfig, Upstream.None) }.exceptionOrNull()
        assertTrue(ex is IllegalArgumentException)
    }

    @Test
    fun `probe возвращает Failure — URnetwork не SOCKS engine`() = runTest {
        val (e, _, _) = urnetworkContractEngine()
        val r = e.probe()
        val f = assertIs<ru.ozero.enginescore.ProbeResult.Failure>(r)
        assertTrue(f.reason.contains("SOCKS", ignoreCase = true))
    }

    @Test
    fun `stats возвращает StateFlow с initial empty EngineStats`() = runTest {
        val (e, _, _) = urnetworkContractEngine()
        val initial = e.stats().first()
        assertEquals(ru.ozero.enginescore.EngineStats(), initial)
    }

    @Test
    fun `capabilities — supportsUpstreamSocks=false`() {
        val (e, _, _) = urnetworkContractEngine()
        assertEquals(false, e.capabilities.supportsUpstreamSocks)
        assertEquals(true, e.capabilities.supportsTcp)
        assertEquals(true, e.capabilities.supportsUdp)
        assertEquals(true, e.capabilities.requiresServer)
    }

    @Test
    fun `start success всегда возвращает socksPort=0 — URnetwork TUN-only без SOCKS`() = runTest {
        val cfg = EngineConfig.Urnetwork(jwtToken = "", socksPort = 4242)
        val (e, _, _) = urnetworkContractEngine(byJwt = "j", byClientJwt = "cj")
        val r = e.start(cfg, Upstream.None)
        val s = assertIs<StartResult.Success>(r)
        assertEquals(0, s.socksPort)
    }

    @Test
    fun `tunSpec не null — URnetwork требует custom TUN params`() = runTest {
        val (e, _, _) = urnetworkContractEngine()
        val spec = e.tunSpec()
        assertNotNull(spec)
        assertEquals(1440, spec.mtu)
        assertEquals(false, spec.blocking)
        assertEquals("169.254.2.1", spec.ipv4Address)
        assertTrue(spec.dnsServers.contains("1.1.1.1"))
        assertTrue(spec.excludeRfc1918)
    }

}
