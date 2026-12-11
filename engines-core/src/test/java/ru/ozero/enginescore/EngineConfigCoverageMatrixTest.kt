package ru.ozero.enginescore

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class EngineConfigCoverageMatrixTest {

    @Test
    fun `every concrete engine config maps to its engine id`() {
        val configs = listOf(
            EngineConfig.ByeDpi() to EngineId.BYEDPI,
            EngineConfig.Urnetwork(jwtToken = "secret-jwt") to EngineId.URNETWORK,
            EngineConfig.Warp to EngineId.WARP,
            EngineConfig.WarpProxy() to EngineId.WARP,
            EngineConfig.MasterDns(configToml = "secret-config", resolvers = listOf("1.1.1.1")) to EngineId.MASTERDNS,
            EngineConfig.Singbox(beanBlob = byteArrayOf(1), protocolType = 1) to EngineId.SINGBOX,
            EngineConfig.Opera() to EngineId.OPERA,
            EngineConfig.TelegramWss() to EngineId.TGWSS,
            EngineConfig.GfVpn to EngineId.GFVPN,
            EngineConfig.Masque(profileJson = "secret-profile", transport = "quic") to EngineId.MASQUE,
            EngineConfig.Fptn(token = "secret-token") to EngineId.FPTN,
        )

        configs.forEach { (config, expectedEngine) ->
            assertEquals(expectedEngine, config.engineId, config::class.simpleName)
        }

        val engineFlags = EngineId.entries.associate { it to (it.displayName.isNotBlank() to it.manualStandaloneOnly) }
        assertEquals(EngineId.entries.toSet(), engineFlags.keys)
        assertTrue(engineFlags.values.all { (hasDisplayName, _) -> hasDisplayName })
        assertEquals(setOf(EngineId.TGWSS), engineFlags.filterValues { it.second }.keys)
        assertTrue(EngineId.entries.none(EngineId::isStub))
    }

    @Test
    fun `singbox configuration equality matrix compares arrays and every semantic field`() {
        val wireGuard = WireGuardOutboundConfig(
            privateKey = "private-wireguard-key",
            peerPublicKey = "peer-public-key",
            serverHost = "wg.example",
            serverPort = 51820,
            localAddresses = listOf("10.0.0.2/32"),
        )
        val base = EngineConfig.Singbox(
            beanBlob = byteArrayOf(1, 2),
            protocolType = 7,
            autoSelectBeanBlobs = listOf(byteArrayOf(3, 4)),
            autoSelectProfileIds = listOf(11L),
            chainBeanBlobs = listOf(byteArrayOf(5, 6)),
            chainProfileIds = listOf(12L),
            missingChainProfileIds = setOf(13L),
            wireGuardConfig = wireGuard,
            proxyMode = true,
            dnsServers = listOf("1.1.1.1"),
            ipv6Enabled = true,
            profileId = 14L,
        )
        val equalByContent = base.copy(
            beanBlob = byteArrayOf(1, 2),
            autoSelectBeanBlobs = listOf(byteArrayOf(3, 4)),
            chainBeanBlobs = listOf(byteArrayOf(5, 6)),
        )

        assertTrue(base == equalByContent)
        assertEquals(base.hashCode(), equalByContent.hashCode())
        assertTrue(base == base)
        assertFalse(base.equals(EngineConfig.Warp))

        val differences = listOf(
            base.copy(beanBlob = byteArrayOf(9)),
            base.copy(protocolType = 8),
            base.copy(profileId = 15L),
            base.copy(autoSelectBeanBlobs = listOf(byteArrayOf(9))),
            base.copy(autoSelectBeanBlobs = listOf(byteArrayOf(3, 4), byteArrayOf(9))),
            base.copy(autoSelectProfileIds = listOf(99L)),
            base.copy(chainBeanBlobs = listOf(byteArrayOf(9))),
            base.copy(chainBeanBlobs = listOf(byteArrayOf(5, 6), byteArrayOf(9))),
            base.copy(chainProfileIds = listOf(99L)),
            base.copy(missingChainProfileIds = emptySet()),
            base.copy(wireGuardConfig = null),
            base.copy(proxyMode = false),
            base.copy(dnsServers = listOf("8.8.8.8")),
            base.copy(ipv6Enabled = false),
        )
        differences.forEachIndexed { index, different ->
            assertNotEquals(base, different, "singbox field matrix case $index")
        }
    }

    @Test
    fun `sensitive engine configuration strings are redacted in diagnostics`() {
        val configs = listOf(
            EngineConfig.Urnetwork(jwtToken = "secret-urnetwork-token"),
            EngineConfig.MasterDns(configToml = "secret-masterdns-config", resolvers = listOf("1.1.1.1")),
            EngineConfig.Singbox(beanBlob = "secret-singbox-payload".toByteArray(), protocolType = 1),
            EngineConfig.Masque(profileJson = "secret-masque-profile", transport = "quic"),
            EngineConfig.Fptn(token = "secret-fptn-token"),
        )
        val secrets = listOf(
            "secret-urnetwork-token",
            "secret-masterdns-config",
            "secret-singbox-payload",
            "secret-masque-profile",
            "secret-fptn-token",
        )

        configs.zip(secrets).forEach { (config, secret) ->
            assertFalse(config.toString().contains(secret), "${config::class.simpleName} leaked config data")
        }

        val wireGuardConfig = EngineConfig.Singbox(
            beanBlob = byteArrayOf(1),
            protocolType = 1,
            wireGuardConfig = WireGuardOutboundConfig(
                privateKey = "private-wireguard-key",
                peerPublicKey = "peer-public-key",
                serverHost = "wg.example",
                serverPort = 51820,
                localAddresses = listOf("10.0.0.2/32"),
            ),
        )
        val diagnostic = wireGuardConfig.toString()
        assertFalse(diagnostic.contains("private-wireguard-key"))
        assertFalse(diagnostic.contains("peer-public-key"))
        assertTrue(diagnostic.contains("wg=WireGuardOutboundConfig"))
    }
}
