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

class EngineWarpTunContractTest {

    @Test
    fun `tunSpec без active config регистрирует через autoConfig`() = runTest {
        val (e, auto, _) = warpContractEngine(activeConfig = null)
        val spec = e.tunSpec()
        assertNotNull(spec)
        assertEquals(1, auto.registerCalls)
    }

    @Test
    fun `tunSpec возвращает корректные параметры из WarpConfig`() = runTest {
        val (e, _, _) = warpContractEngine(activeConfig = warpContractSampleConfig)
        val spec = e.tunSpec()!!
        assertEquals("WARP", spec.sessionName)
        assertEquals(warpContractSampleConfig.mtu, spec.mtu)
        assertEquals("172.16.0.2", spec.ipv4Address)
        assertEquals(32, spec.ipv4PrefixLength)
        assertEquals("2606:4700::1", spec.ipv6Address)
        assertEquals(128, spec.ipv6PrefixLength)
        assertEquals(warpContractSampleConfig.dnsServers, spec.dnsServers)
        assertTrue(spec.allowFamilyV4)
        assertTrue(spec.allowFamilyV6)
        assertTrue(spec.routeAllV4)
    }

    @Test
    fun `tunSpec selective AllowedIPs добавляет только peer routes`() = runTest {
        val selective = warpContractSampleConfig.copy(allowedIps = listOf("1.1.1.0/24", "8.8.8.8/32"))
        val (e, _, _) = warpContractEngine(activeConfig = selective)
        val spec = e.tunSpec()!!
        assertEquals(false, spec.routeAllV4)
        assertEquals(listOf("1.1.1.0/24", "8.8.8.8/32"), spec.routeCidrsV4)
    }

    @Test
    fun `tunSpec rawIni selective AllowedIPs переопределяет legacy config default`() = runTest {
        val raw = """
            [Interface]
            PrivateKey = p
            Address = 172.16.0.2/32, 2606:4700::1/128
            DNS = 1.1.1.1
            MTU = 1280

            [Peer]
            PublicKey = PP
            AllowedIPs = 1.1.1.0/24, 8.8.8.8/32
            Endpoint = 162.159.192.1:2408
            PersistentKeepalive = 25
        """.trimIndent()
        val (e, _, _) = warpContractEngine(activeConfig = warpContractSampleConfig, activeRawIni = raw)
        val spec = e.tunSpec()!!
        assertEquals(false, spec.routeAllV4)
        assertEquals(listOf("1.1.1.0/24", "8.8.8.8/32"), spec.routeCidrsV4)
    }

    @Test
    fun `tunSpec без IPv6 → IPv6 blackhole route без AWG IPv6`() = runTest {
        val noV6 = warpContractSampleConfig.copy(interfaceAddressV6 = "")
        val (e, _, _) = warpContractEngine(activeConfig = noV6)
        val spec = e.tunSpec()!!
        assertTrue(spec.allowFamilyV6)
        assertEquals(EngineWarp.WARP_IPV6_BLACKHOLE_ADDRESS, spec.ipv6Address)
        assertEquals(EngineWarp.WARP_IPV6_BLACKHOLE_PREFIX, spec.ipv6PrefixLength)
        assertTrue(spec.routeAllV6)
    }

    @Test
    fun `tunSpec при register failure → null`() = runTest {
        val (e, _, _) = warpContractEngine(
            activeConfig = null,
            autoConfigResult = Result.failure<RegisteredWarpConfig>(java.io.IOException("net")),
        )
        assertNull(e.tunSpec())
    }

    @Test
    fun `attachTun с rawIniOverride в slot — bridge получает raw INI без модификаций (passthrough)`() = runTest {
        val rawIni = """
            [Interface]
            PrivateKey = ${warpContractSampleConfig.privateKey}
            Address = 172.16.0.2/32
            Jc = 5
            I1 = <b 0xdeadbeef>

            [Peer]
            PublicKey = ${warpContractSampleConfig.peerPublicKey}
            Endpoint = ${warpContractSampleConfig.peerEndpoint}
        """.trimIndent()
        val bridge = FakeWarpSdkBridge()
        val (e, _, _) = warpContractEngine(
            activeConfig = warpContractSampleConfig, activeRawIni = rawIni, bridge = bridge,
        )
        e.start(EngineConfig.Warp, Upstream.None)
        e.attachTun(tunFd = 7)
        assertTrue(
            bridge.lastIni!!.contains("I1 = <b 0xdeadbeef>"),
            "rawIni passthrough — I1 должен передаться в bridge",
        )
    }

    @Test
    fun `auto-register сохраняет rawIni в slot (для passthrough при следующем start)`() = runTest {
        val raw = "[Interface]\nPrivateKey = abc\n[Peer]\nPublicKey = def\nEndpoint = h:1\n"
        val (e, _, store) = warpContractEngine(
            activeConfig = null,
            autoConfigResult = Result.success(RegisteredWarpConfig(warpContractSampleConfig, raw)),
        )
        e.start(EngineConfig.Warp, Upstream.None)
        assertEquals(raw, store.lastAdded?.rawIni, "auto-config rawIni сохраняется в slot")
    }

    @Test
    fun `start требует Upstream None`() = runTest {
        val (e, _, _) = warpContractEngine(activeConfig = warpContractSampleConfig)
        runCatching { e.start(EngineConfig.Warp, Upstream.Socks5("127.0.0.1", 1080)) }
            .fold(
                onSuccess = { assertIs<StartResult.Failure>(it) },
                onFailure = { assertTrue(it is IllegalArgumentException) },
            )
    }

    @Test
    fun `tunSpec — конфиг без IPv6 → IPv6 fail-closed blackhole`() = runTest {
        val noV6Config = warpContractSampleConfig.copy(interfaceAddressV6 = "")
        val (e, _, _) = warpContractEngineIpv6(ipv6Enabled = false, activeConfig = noV6Config)
        e.start(EngineConfig.Warp, Upstream.None)
        val spec = e.tunSpec() ?: error("tunSpec null")
        assertTrue(spec.allowFamilyV6, "allowFamilyV6 must stay enabled so Android routes IPv6 into WARP TUN")
        assertEquals(EngineWarp.WARP_IPV6_BLACKHOLE_ADDRESS, spec.ipv6Address)
        assertEquals(EngineWarp.WARP_IPV6_BLACKHOLE_PREFIX, spec.ipv6PrefixLength)
        assertTrue(spec.routeAllV6, "IPv6 must fail closed instead of bypassing WARP on dual-stack networks")
    }

    @Test
    fun `tunSpec — конфиг с IPv6 и ipv6Enabled=false → IPv6 fail-closed blackhole`() = runTest {
        val (e, _, _) = warpContractEngineIpv6(ipv6Enabled = false)
        e.start(EngineConfig.Warp, Upstream.None)
        val spec = e.tunSpec() ?: error("tunSpec null")
        assertTrue(spec.allowFamilyV6, "allowFamilyV6 must stay enabled so Android cannot bypass WARP over IPv6")
        assertEquals(EngineWarp.WARP_IPV6_BLACKHOLE_ADDRESS, spec.ipv6Address)
        assertEquals(EngineWarp.WARP_IPV6_BLACKHOLE_PREFIX, spec.ipv6PrefixLength)
        assertTrue(spec.routeAllV6, "Disabled WARP IPv6 must become a TUN blackhole, not direct network bypass")
    }

    @Test
    fun `tunSpec — конфиг с IPv6 и ipv6Enabled=true → IPv6 из config`() = runTest {
        val (e, _, _) = warpContractEngineIpv6(ipv6Enabled = true)
        e.start(EngineConfig.Warp, Upstream.None)
        val spec = e.tunSpec() ?: error("tunSpec null")
        assertTrue(spec.allowFamilyV6)
        assertEquals("2606:4700::1", spec.ipv6Address)
    }

    @Test
    fun `attachTun — конфиг без IPv6 → ini без IPv6 строк`() = runTest {
        val raw = """
            [Interface]
            PrivateKey = abc
            Address = 172.16.0.2/32
            DNS = 1.1.1.1
            MTU = 1280

            [Peer]
            PublicKey = X
            AllowedIPs = 0.0.0.0/0
            Endpoint = 162.159.192.1:2408
        """.trimIndent()
        val noV6Config = warpContractSampleConfig.copy(interfaceAddressV6 = "")
        val bridge = FakeWarpSdkBridge()
        val (e, _, _) = warpContractEngineIpv6(
            ipv6Enabled = false, activeConfig = noV6Config, activeRawIni = raw, bridge = bridge,
        )
        e.start(EngineConfig.Warp, Upstream.None)
        e.attachTun(tunFd = 42)
        val ini = bridge.lastIni ?: error("ini missing")
        assertFalse(ini.contains("::/0"), "::/0 absent — config has no IPv6. INI:\n$ini")
        assertTrue(ini.contains("0.0.0.0/0"), "IPv4 routing preserved. INI:\n$ini")
        assertTrue(ini.contains("172.16.0.2"), "IPv4 address preserved. INI:\n$ini")
    }

    @Test
    fun `attachTun — конфиг с IPv6 при ipv6Enabled=false → ipv6 route stripped из INI`() = runTest {
        val raw = """
            [Interface]
            PrivateKey = abc
            Address = 172.16.0.2/32, 2606:4700::1/128
            DNS = 1.1.1.1, 2606:4700::1
            MTU = 1280

            [Peer]
            PublicKey = X
            AllowedIPs = 0.0.0.0/0, ::/0
            Endpoint = 162.159.192.1:2408
        """.trimIndent()
        val bridge = FakeWarpSdkBridge()
        val (e, _, _) = warpContractEngineIpv6(ipv6Enabled = false, activeRawIni = raw, bridge = bridge)
        e.start(EngineConfig.Warp, Upstream.None)
        e.attachTun(tunFd = 42)
        val ini = bridge.lastIni ?: error("ini missing")
        assertFalse(ini.contains("::/0"), "::/0 must be stripped — user disabled IPv6. INI:\n$ini")
        assertTrue(ini.contains("0.0.0.0/0"), "IPv4 routing preserved. INI:\n$ini")
    }

    @Test
    fun `attachTun ini С IPv6 при ipv6Enabled=true`() = runTest {
        val raw = """
            [Interface]
            PrivateKey = abc
            Address = 172.16.0.2/32, 2606:4700::1/128

            [Peer]
            PublicKey = X
            AllowedIPs = 0.0.0.0/0, ::/0
            Endpoint = 162.159.192.1:2408
        """.trimIndent()
        val bridge = FakeWarpSdkBridge()
        val (e, _, _) = warpContractEngineIpv6(ipv6Enabled = true, activeRawIni = raw, bridge = bridge)
        e.start(EngineConfig.Warp, Upstream.None)
        e.attachTun(tunFd = 42)
        val ini = bridge.lastIni ?: error("ini missing")
        assertTrue(ini.contains("::/0"), "::/0 preserved. INI:\n$ini")
        assertTrue(ini.contains("2606:4700::1"), "IPv6 address preserved. INI:\n$ini")
    }

}
