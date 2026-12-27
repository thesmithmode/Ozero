package ru.ozero.singboxfmt

import org.json.JSONObject
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ManualProfileValidationTest {
    private fun tor() = LocalProxyBean().apply { protocol = "tor" }

    private fun psiphon() = LocalProxyBean().apply {
        protocol = "psiphon"
        propagationChannelId = "channel"
        sponsorId = "sponsor"
        targetServerEntry = "a1".repeat(16)
    }

    private fun vpn() = EnterpriseVpnBean().apply {
        protocol = "ikev2"
        serverAddress = "203.0.113.1"
        serverPort = 500
        serverName = "vpn.example.org"
        username = "user"
        password = "password"
    }

    @Test
    fun localProfilesRoundTripThroughJsonAndStorage() {
        val profiles = listOf(tor().apply { serverPort = 9050 }, psiphon(), psiphon().apply { egressRegion = "US" })
        for (original in profiles) {
            assertTrue(original.isValid())
            val json = JSONObject(original.toJson())
            assertEquals(original.protocol, json.getString("type"))
            val parsed = LocalProxyBean.fromJson(json.toString())!!
            assertEquals(original.protocol, parsed.protocol)
            assertEquals(original.serverPort, parsed.serverPort)
            assertEquals(original.propagationChannelId, parsed.propagationChannelId)
            assertEquals(original.sponsorId, parsed.sponsorId)
            assertEquals(original.targetServerEntry, parsed.targetServerEntry)
            assertEquals(original.egressRegion, parsed.egressRegion)
            assertEquals(if (original.protocol == "tor") "Tor" else "Psiphon", original.protocolLabel())
            val blob = KryoSerializer.serialize(original)
            assertEquals(8, blob[5].toInt())
            val restored = assertIs<LocalProxyBean>(KryoSerializer.deserialize<AbstractBean>(blob))
            assertEquals(original.toJson(), restored.toJson())
            val portable = PortableProfileJson.encode(original)
            assertEquals("local-proxy", portable.getString("kind"))
            assertEquals(original.toJson(), assertIs<LocalProxyBean>(PortableProfileJson.decode(portable)).toJson())
        }
        assertEquals(1080, LocalProxyBean.fromJson("""{"type":"tor","host":"127.0.0.1","port":1080}""")!!.serverPort)
    }

    @Test
    fun localProxyRejectsInvalidEndpointsAndProtocolSpecificSettings() {
        val invalid = listOf(
            tor().apply { serverAddress = "localhost" },
            tor().apply { serverPort = 0 },
            tor().apply { serverPort = 65536 },
            tor().apply { protocol = "unknown" },
            tor().apply { propagationChannelId = "channel" },
            tor().apply { sponsorId = "sponsor" },
            tor().apply { targetServerEntry = "aa" },
            tor().apply { egressRegion = "US" },
            psiphon().apply { propagationChannelId = " " },
            psiphon().apply { sponsorId = "bad\nvalue" },
            psiphon().apply { sponsorId = "x".repeat(65537) },
            psiphon().apply { targetServerEntry = "a".repeat(31) },
            psiphon().apply { targetServerEntry = "a".repeat(33) },
            psiphon().apply { targetServerEntry = "g".repeat(32) },
            psiphon().apply { targetServerEntry = "a".repeat(65538) },
            psiphon().apply { egressRegion = "us" },
        )
        for (bean in invalid) {
            assertFalse(bean.isValid())
            assertFailsWith<IllegalArgumentException> { bean.toJson() }
            assertFailsWith<IllegalArgumentException> { PortableProfileJson.encode(bean) }
        }
        val valid = psiphon().apply {
            targetServerEntry = "AB09".repeat(8)
            egressRegion = "GB"
        }
        assertTrue(valid.isValid())
    }

    @Test
    fun localJsonRejectsUnknownFieldsTypesAndInvalidValues() {
        val rejected = listOf(
            "not json",
            "{}",
            """{"type":3}""",
            """{"type":"other"}""",
            """{"type":"tor","port":1080,"extra":true}""",
            """{"type":"tor","port":"1080"}""",
            """{"type":"tor","port":1080,"host":1}""",
            """{"type":"tor","port":1080,"host":"localhost"}""",
            """{"type":"tor","port":0}""",
            """{"type":"psiphon","PropagationChannelId":"c","SponsorId":"s"}""",
            """{"type":"psiphon","PropagationChannelId":1,"SponsorId":"s","TargetServerEntry":"${"a".repeat(32)}"}""",
            """{"type":"psiphon","PropagationChannelId":"c","SponsorId":"s",""" +
                """"TargetServerEntry":"${"a".repeat(32)}","EgressRegion":1}""",
            " ".repeat(128 * 1024 + 1),
        )
        for (json in rejected) assertNull(LocalProxyBean.fromJson(json))
        val tampered = PortableProfileJson.encode(tor())
        tampered.getJSONObject("values").put("serverAddress", "localhost")
        assertFailsWith<IllegalArgumentException> { PortableProfileJson.decode(tampered) }
    }

    @Test
    fun vpnHealthCheckRequiresBoundedHttpsEndpointAndValidDnsLabels() {
        for (url in listOf(
            "", "https://check.example.org/generate_204", "https://check.example.org:1/generate_204",
            "https://check.example.org:65535/generate_204",
        )) {
            assertTrue(vpn().apply { healthCheckUrl = url }.isValid(), url)
        }
        for (url in listOf(
            "http://check.example.org/generate_204", "https://check.example.org/other",
            "https://check.example.org:0/generate_204", "https://check.example.org:65536/generate_204",
            "https://-check.example.org/generate_204", "https://check..example.org/generate_204",
            "https://${"a".repeat(254)}/generate_204", "https://check.example.org/generate_204?x=1",
        )) {
            assertFalse(vpn().apply { healthCheckUrl = url }.isValid(), url)
        }
    }

    @Test
    fun vpnRejectsExcludedGatewayRangesAndAcceptsTheirBoundaries() {
        for (address in listOf(
            "100.127.0.1", "169.254.0.1", "172.16.0.1", "172.31.0.1", "192.0.0.1", "192.88.99.1",
            "198.18.0.1", "198.19.0.1",
        )) {
            assertFalse(vpn().apply { serverAddress = address }.isValid(), address)
        }
        for (address in listOf(
            "100.63.0.1", "100.128.0.1", "169.253.0.1", "172.15.0.1", "172.32.0.1", "192.0.2.1",
            "192.88.98.1", "198.17.0.1", "198.20.0.1",
        )) {
            assertTrue(vpn().apply { serverAddress = address }.isValid(), address)
        }
    }

    @Test
    fun vpnEnforcesTextLengthsAndPortableDecodeValidation() {
        val maximum = vpn().apply {
            username = "u".repeat(256)
            password = "p".repeat(2048)
            name = "n".repeat(128)
        }
        assertTrue(maximum.isValid())
        assertFalse(vpn().apply { username = "u".repeat(257) }.isValid())
        assertFalse(vpn().apply { password = "p".repeat(2049) }.isValid())
        assertFalse(vpn().apply { name = "n".repeat(129) }.isValid())
        val tampered = PortableProfileJson.encode(vpn())
        tampered.getJSONObject("values").put("healthCheckUrl", "http://check.example.org/generate_204")
        assertFailsWith<IllegalArgumentException> { PortableProfileJson.decode(tampered) }
    }
}
