package ru.ozero.enginewarp

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.EnginePlugin
import ru.ozero.enginescore.ExitNodeStrategy
import ru.ozero.enginescore.IpProbeRoute
import ru.ozero.enginescore.StartResult
import ru.ozero.enginescore.TunAttachResult
import ru.ozero.enginescore.TunFdAcceptor
import ru.ozero.enginescore.Upstream
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

class EngineWarpContractTest {

    @Test
    fun `id равен WARP`() {
        val (e, _, _) = warpContractEngine()
        assertEquals(EngineId.WARP, e.id)
    }

    @Test
    fun `preflight before start uses fallback target`() = runTest {
        val (e, _, _) = warpContractEngine()
        val (host, port) = (e.preflight() as WarpPreflight).resolveTarget()
        assertEquals("1.1.1.1", host)
        assertEquals(443, port)
    }

    @Test
    fun `EngineWarp implements TunFdAcceptor`() {
        val (e, _, _) = warpContractEngine()
        assertTrue(e is TunFdAcceptor)
    }

    @Test
    fun `tunSpec rawIni keeps DNS Address MTU and AllowedIPs from one conf`() = runTest {
        val raw = """
            [Interface]
            PrivateKey = raw-private
            Address = 172.16.9.2/32, 2606:4700:110::9/128
            DNS = 176.99.11.77, 80.78.247.254, 2a00:f940:2:4:2::5d1b
            MTU = 1280

            [Peer]
            PublicKey = raw-peer
            AllowedIPs = 203.0.113.0/24, 2001:db8:feed::/48
            Endpoint = 162.159.192.1:4500
            PersistentKeepalive = 25
        """.trimIndent()
        val staleSlotConfig = warpContractSampleConfig.copy(
            interfaceAddressV4 = "10.10.10.10/32",
            interfaceAddressV6 = "2001:db8::1/128",
            dnsServers = listOf("1.1.1.1"),
            allowedIps = listOf("0.0.0.0/0", "::/0"),
        )
        val (e, _, _) = warpContractEngine(activeConfig = staleSlotConfig, activeRawIni = raw, ipv6Enabled = true)

        val spec = e.tunSpec()!!

        assertEquals("172.16.9.2", spec.ipv4Address)
        assertEquals("2606:4700:110::9", spec.ipv6Address)
        assertEquals(
            listOf("176.99.11.77", "80.78.247.254", "2a00:f940:2:4:2::5d1b"),
            spec.dnsServers,
        )
        assertEquals(false, spec.routeAllV4)
        assertEquals(listOf("203.0.113.0/24"), spec.routeCidrsV4)
        assertEquals(false, spec.routeAllV6)
        assertEquals(listOf("2001:db8:feed::/48"), spec.routeCidrsV6)
    }

    @Test
    fun `start без active config регистрирует и кеширует ini`() = runTest {
        val (e, auto, store) = warpContractEngine(activeConfig = null)
        val r = e.start(EngineConfig.Warp, Upstream.None)
        assertIs<StartResult.Success>(r)
        assertEquals(1, auto.registerCalls)
        assertEquals(warpContractSampleConfig, store.lastAdded?.config)
    }

    @Test
    fun `preflight after start resolves configured peer endpoint`() = runTest {
        val (e, _, _) = warpContractEngine(activeConfig = warpContractSampleConfig)
        val startResult = e.start(EngineConfig.Warp, Upstream.None)
        assertIs<StartResult.Success>(startResult)
        val (host, port) = (e.preflight() as WarpPreflight).resolveTarget()
        assertEquals("162.159.192.1", host)
        assertEquals(443, port)
    }

    @Test
    fun `start с active config пропускает register`() = runTest {
        val (e, auto, _) = warpContractEngine(activeConfig = warpContractSampleConfig)
        val r = e.start(EngineConfig.Warp, Upstream.None)
        assertIs<StartResult.Success>(r)
        assertEquals(0, auto.registerCalls)
    }

    @Test
    fun `start without cached config resolves fresh and cached start skips auto register`() = runTest {
        val (e, auto, store) = warpContractEngine(
            activeConfig = null,
            autoConfigResult = Result.success(RegisteredWarpConfig(warpContractSampleConfig, "[Interface]\n[Peer]\n")),
        )

        val first = e.start(EngineConfig.Warp, Upstream.None)
        store.clear()
        val second = e.start(EngineConfig.Warp, Upstream.None)

        assertIs<StartResult.Success>(first)
        assertIs<StartResult.Success>(second)
        assertEquals(1, auto.registerCalls)
    }

    @Test
    fun `start после tunSpec не вызывает resolveActive повторно — register не более 1 раза`() = runTest {
        val (e, auto, _) = warpContractEngine(activeConfig = null)
        e.tunSpec()
        val registerAfterTunSpec = auto.registerCalls
        e.start(EngineConfig.Warp, Upstream.None)
        assertEquals(
            registerAfterTunSpec,
            auto.registerCalls,
            "start() не должен повторно вызывать resolveActive если tunSpec уже установил config",
        )
    }

    @Test
    fun `register failure → StartResult Failure`() = runTest {
        val (e, _, _) = warpContractEngine(
            activeConfig = null,
            autoConfigResult = Result.failure<RegisteredWarpConfig>(java.io.IOException("net down")),
        )
        val r = e.start(EngineConfig.Warp, Upstream.None)
        assertIs<StartResult.Failure>(r)
    }

    @Test
    fun `start не зовёт bridge attachTun — это делает VpnService`() = runTest {
        val bridge = FakeWarpSdkBridge()
        val (e, _, _) = warpContractEngine(activeConfig = warpContractSampleConfig, bridge = bridge)
        e.start(EngineConfig.Warp, Upstream.None)
        assertEquals(0, bridge.attachCalls, "start не должен звать attachTun — fd ещё не известен")
    }

    @Test
    fun `attachTun без start → Failure`() = runTest {
        val (e, _, _) = warpContractEngine(activeConfig = warpContractSampleConfig)
        val r = e.attachTun(tunFd = 42)
        assertIs<TunAttachResult.Failure>(r)
    }

    @Test
    fun `attachTun после start вызывает bridge attachTun с ini и uapiPath`() = runTest {
        val bridge = FakeWarpSdkBridge()
        val (e, _, _) = warpContractEngine(
            activeConfig = warpContractSampleConfig,
            bridge = bridge,
            uapiPath = "/data/data/test",
        )
        e.start(EngineConfig.Warp, Upstream.None)
        val r = e.attachTun(tunFd = 7)
        assertIs<TunAttachResult.Success>(r)
        assertEquals(1, bridge.attachCalls)
        assertEquals(7, bridge.lastFd)
        assertEquals("/data/data/test", bridge.lastUapi)
        assertNotNull(bridge.lastIni)
        assertTrue(bridge.lastIni!!.contains("PrivateKey = ${warpContractSampleConfig.privateKey}"))
        assertTrue(bridge.lastIni!!.contains("Endpoint = ${warpContractSampleConfig.peerEndpoint}"))
    }

    @Test
    fun `attachTun проксирует bridge Failure`() = runTest {
        val bridge = FakeWarpSdkBridge(
            attachResult = WarpSdkBridge.AttachResult.Failed("awgTurnOn handle=-1"),
        )
        val (e, _, _) = warpContractEngine(activeConfig = warpContractSampleConfig, bridge = bridge)
        e.start(EngineConfig.Warp, Upstream.None)
        val r = e.attachTun(tunFd = 7)
        val f = assertIs<TunAttachResult.Failure>(r)
        assertTrue(f.reason.contains("awgTurnOn"))
    }

    @Test
    fun `stop вызывает bridge detachTun`() = runTest {
        val bridge = FakeWarpSdkBridge()
        val (e, _, _) = warpContractEngine(activeConfig = warpContractSampleConfig, bridge = bridge)
        e.start(EngineConfig.Warp, Upstream.None)
        e.stop()
        assertEquals(1, bridge.detachCalls)
    }

    @Test
    fun `ipProbeRoute до start возвращает Unavailable — WARP не подключён`() = runTest {
        val (e, _, _) = warpContractEngine(activeConfig = warpContractSampleConfig)
        val route = e.ipProbeRoute(socksPort = 0)
        assertIs<IpProbeRoute.Unavailable>(route)
    }

    @Test
    fun `ipProbeRoute после start возвращает StaticLocation Cloudflare WARP`() = runTest {
        val (e, _, _) = warpContractEngine(activeConfig = warpContractSampleConfig)
        e.start(EngineConfig.Warp, Upstream.None)
        val route = e.ipProbeRoute(socksPort = 0)
        val loc = assertIs<IpProbeRoute.StaticLocation>(route)
        assertEquals("Cloudflare WARP", loc.country)
        assertNull(loc.countryCode)
    }

    @Test
    fun `exitNodeStrategy after start returns ProviderLabel and not DirectHttp`() = runTest {
        val (e, _, _) = warpContractEngine(activeConfig = warpContractSampleConfig)
        e.start(EngineConfig.Warp, Upstream.None)
        val strategy = e.exitNodeStrategy(socksPort = 0)
        val label = assertIs<ExitNodeStrategy.ProviderLabel>(strategy)
        assertEquals("Cloudflare WARP", label.label)
        assertFalse(strategy is ExitNodeStrategy.DirectHttp)
    }

    @Test
    fun `exitNodeStrategy in proxy mode returns ViaSocks for real exit IP probe`() = runTest {
        val bridge = FakeWarpSdkBridge(proxyResult = WarpSdkBridge.ProxyResult.Success)
        val (e, _, _) = warpContractEngine(activeConfig = warpContractSampleConfig, bridge = bridge)
        val result = e.start(EngineConfig.WarpProxy(socksPort = 10991), Upstream.None)

        assertIs<StartResult.Success>(result)
        val strategy = e.exitNodeStrategy(socksPort = 0)
        val socks = assertIs<ExitNodeStrategy.ViaSocks>(strategy)
        assertEquals("127.0.0.1", socks.host)
        assertEquals(10991, socks.port)
        assertEquals(1, bridge.startProxyCalls)
    }

    @Test
    fun `ipProbeRoute не возвращает Default — иначе fetch покажет реальный IP вместо WARP`() = runTest {
        val (e, _, _) = warpContractEngine(activeConfig = warpContractSampleConfig)
        e.start(EngineConfig.Warp, Upstream.None)
        val route = e.ipProbeRoute(socksPort = 0)
        assertFalse(
            route is IpProbeRoute.Default,
            "WARP обязан override'ить ipProbeRoute — Default → fetch() из main app → реальный IP " +
                "устройства (с excludeSelf=true). Регрессия защиты: возврат к Default ввёл бы UX обман " +
                "пользователю.",
        )
    }

}
