package ru.ozero.enginescore

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.settings.HostsMode

/** Covers the shared engine configuration models that the desktop build compiles in. */
class DesktopEngineConfigModelTest {
    private val wireGuard = WireGuardOutboundConfig(
        privateKey = "private-secret",
        peerPublicKey = "peer",
        serverHost = "203.0.113.1",
        serverPort = 2408,
        localAddresses = listOf("10.0.0.2/32", "fd00::2/128"),
    )

    private fun singbox(
        blob: ByteArray = byteArrayOf(1, 2, 3),
        auto: List<ByteArray> = listOf(byteArrayOf(4)),
        chain: List<ByteArray> = listOf(byteArrayOf(5)),
        wg: WireGuardOutboundConfig? = wireGuard,
    ) = EngineConfig.Singbox(
        beanBlob = blob,
        protocolType = 7,
        autoSelectBeanBlobs = auto,
        autoSelectProfileIds = listOf(1L),
        chainBeanBlobs = chain,
        chainProfileIds = listOf(2L),
        missingChainProfileIds = setOf(3L),
        wireGuardConfig = wg,
        proxyMode = true,
        ipv6Enabled = true,
        profileId = 9L,
    )

    @Test
    fun `every engine config reports its engine id and defaults`() {
        val byeDpi = EngineConfig.ByeDpi()
        assertEquals(EngineId.BYEDPI, byeDpi.engineId)
        assertEquals(1080, byeDpi.socksPort)
        assertEquals(HostsMode.DISABLED, byeDpi.hostsMode)
        assertEquals(EngineId.URNETWORK, EngineConfig.Urnetwork("jwt").engineId)
        assertEquals(EngineId.WARP, EngineConfig.Warp.engineId)
        assertEquals(EngineId.WARP, EngineConfig.WarpProxy().engineId)
        assertEquals(10811, EngineConfig.WarpProxy().socksPort)
        assertEquals(EngineId.MASTERDNS, EngineConfig.MasterDns("toml", listOf("1.1.1.1")).engineId)
        assertEquals(EngineId.SINGBOX, singbox().engineId)
        assertEquals(EngineId.OPERA, EngineConfig.Opera().engineId)
        assertEquals("EU", EngineConfig.Opera().region)
        assertEquals(EngineId.TGWSS, EngineConfig.TelegramWss().engineId)
        assertTrue(EngineConfig.TelegramWss().tunnelMode)
        assertEquals(EngineId.GFVPN, EngineConfig.GfVpn.engineId)
        assertEquals(EngineId.MASQUE, EngineConfig.Masque("{}", "h3").engineId)
        val fptn = EngineConfig.Fptn()
        assertEquals(EngineId.FPTN, fptn.engineId)
        assertEquals(EngineConfig.Fptn.DEFAULT_BYPASS_METHOD, fptn.bypassMethod)
        assertEquals(EngineConfig.Fptn.DEFAULT_SNI_DOMAIN, fptn.sniDomain)
        assertEquals(EngineConfig.Singbox.DEFAULT_DNS_SERVERS, EngineConfig.Singbox(byteArrayOf(), 1).dnsServers)
    }

    @Test
    fun `secret bearing configs redact their string form`() {
        val urnetwork = EngineConfig.Urnetwork("jwt-secret", region = "de").toString()
        assertFalse("jwt-secret" in urnetwork)
        assertTrue("region=de" in urnetwork)
        val masterDns = EngineConfig.MasterDns("key = \"secret\"", listOf("1.1.1.1", "8.8.8.8")).toString()
        assertFalse("secret" in masterDns)
        assertTrue("2 entries" in masterDns)
        val masque = EngineConfig.Masque("{\"key\":\"secret\"}", "h2", ipv6Enabled = true).toString()
        assertFalse("secret" in masque)
        assertTrue("transport=h2" in masque)
        val fptn = EngineConfig.Fptn(token = "token-secret", selectedServerName = "srv").toString()
        assertFalse("token-secret" in fptn)
        assertTrue("server=srv" in fptn)
        val wg = wireGuard.toString()
        assertFalse("private-secret" in wg)
        assertTrue("addrs=2" in wg)
        val withWg = singbox().toString()
        assertTrue("wg=" in withWg)
        assertFalse("private-secret" in withWg)
        assertFalse("wg=" in singbox(wg = null).toString())
    }

    @Test
    fun `singbox config compares blob contents and every routing field`() {
        val base = singbox()
        assertEquals(base, base)
        assertEquals(base, singbox())
        assertEquals(base.hashCode(), singbox().hashCode())
        assertNotEquals(base, "not a config")
        assertNotEquals(base, singbox(blob = byteArrayOf(9)))
        assertNotEquals(base, singbox(auto = emptyList()))
        assertNotEquals(base, singbox(auto = listOf(byteArrayOf(8))))
        assertNotEquals(base, singbox(chain = emptyList()))
        assertNotEquals(base, singbox(chain = listOf(byteArrayOf(8))))
        assertNotEquals(base, singbox(wg = null))
        assertNotEquals(base, base.copy(protocolType = 8))
        assertNotEquals(base, base.copy(profileId = null))
        assertNotEquals(base, base.copy(autoSelectProfileIds = emptyList()))
        assertNotEquals(base, base.copy(chainProfileIds = emptyList()))
        assertNotEquals(base, base.copy(missingChainProfileIds = emptySet()))
        assertNotEquals(base, base.copy(proxyMode = false))
        assertNotEquals(base, base.copy(dnsServers = listOf("1.1.1.1")))
        assertNotEquals(base, base.copy(ipv6Enabled = false))
        assertNotEquals(base.hashCode(), singbox(wg = null).copy(profileId = null).hashCode())
    }

    @Test
    fun `data configs keep value semantics`() {
        assertEquals(EngineConfig.ByeDpi(hosts = listOf("a")), EngineConfig.ByeDpi(hosts = listOf("a")))
        assertEquals(EngineConfig.Opera(serverAddress = "x").copy(region = "AS").region, "AS")
        assertEquals(EngineConfig.Fptn(maxReconnectAttempts = 3), EngineConfig.Fptn(maxReconnectAttempts = 3))
        assertEquals(wireGuard.copy(mtu = 1400).mtu, 1400)
        assertEquals(WireGuardOutboundConfig.DEFAULT_KEEPALIVE, wireGuard.keepaliveSeconds)
        assertEquals(listOf(HostsMode.DISABLED, HostsMode.WHITELIST, HostsMode.BLACKLIST), HostsMode.entries)
    }
}
