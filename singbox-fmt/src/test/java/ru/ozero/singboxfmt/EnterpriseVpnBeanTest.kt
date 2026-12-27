package ru.ozero.singboxfmt

import org.json.JSONObject
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class EnterpriseVpnBeanTest {
    private fun profile() = EnterpriseVpnBean().apply {
        protocol = "ikev2"
        name = "Office"
        serverAddress = "192.0.2.1"
        serverPort = 500
        serverName = "vpn.example.org"
        username = "identity"
        password = "pass\"word"
    }

    @Test
    fun bothManualProfilesPreserveCredentialsAndServerIdentityAcrossStorageFormats() {
        for ((type, label) in mapOf("ikev2" to "IKEv2", "openconnect" to "OpenConnect")) {
            val original = profile().apply { protocol = type }
            val blob = KryoSerializer.serialize(original)
            assertEquals(7, blob[5].toInt())
            val portable = PortableProfileJson.encode(original)
            assertEquals("enterprise-vpn", portable.getString("kind"))
            val values = listOf(
                KryoSerializer.deserialize<AbstractBean>(blob),
                PortableProfileJson.decode(JSONObject(portable.toString())),
                original.canonicalBeanOrThrow(),
            )
            for (value in values) {
                val bean = assertIs<EnterpriseVpnBean>(value)
                assertIs<ManualProfileBean>(value)
                assertEquals(type, bean.protocol)
                assertEquals(label, bean.protocolLabel())
                assertEquals(original.name, bean.name)
                assertEquals(original.serverAddress, bean.serverAddress)
                assertEquals(original.serverPort, bean.serverPort)
                assertEquals(original.serverName, bean.serverName)
                assertEquals(original.username, bean.username)
                assertEquals(original.password, bean.password)
                assertFalse(bean.toString().contains(bean.password))
                assertTrue(bean.hasRequiredOutboundCredentials())
            }
        }
    }

    @Test
    fun noncanonicalOrLocalAddressesCannotBecomeATunnelBypass() {
        for (host in listOf(
            "", "localhost", "vpn.example.org", "10.0.0.2", "172.16.0.1", "172.31.1.1", "192.168.1.1",
            "169.254.1.1", "100.64.1.2", "0.0.0.0", "127.0.0.2", "224.0.0.1", "255.255.255.255",
            "192.00.2.1", "192.0.2", "192.0.2.1:500", "192.0.2.1.0", "::1", "192.0.2.256", "192.0.2.-1",
        )) {
            assertFalse(profile().apply { serverAddress = host }.isValid(), host)
        }
        for (host in listOf("192.0.2.1", "198.51.100.10", "203.0.113.1", "172.32.0.1", "100.128.0.1")) {
            assertTrue(profile().apply { serverAddress = host }.isValid(), host)
        }
    }

    @Test
    fun identityMustBeADnsNameAndCredentialsMustBeLiteralNonblankText() {
        for (identity in listOf(
            "", "*", "example", "192.0.2.1", "vpn..example", "-vpn.example", "vpn-.example",
            "vpn.example:443", "https://vpn.example", "vpn.example.", "a".repeat(64) + ".example",
            "x.".repeat(130) + "example", "vpn@example.org", "vpn.es\n",
        )) {
            assertFalse(profile().apply { serverName = identity }.isValid(), identity)
        }
        for (missing in listOf("", " ")) {
            assertFalse(profile().apply { username = missing }.hasRequiredOutboundCredentials())
            assertFalse(profile().apply { password = missing }.hasRequiredOutboundCredentials())
        }
        for (bad in listOf("", " ", "line\nbreak", "zero\u0000byte", "a".repeat(2049), "\uD800")) {
            assertFalse(profile().apply { username = bad }.isValid())
            assertFalse(profile().apply { password = bad }.isValid())
        }
        assertFalse(profile().apply { protocol = "other" }.isValid())
        assertFalse(profile().apply { name = "bad\tname" }.isValid())
        assertFalse(profile().apply { serverPort = 0 }.isValid())
        assertFalse(profile().apply { serverPort = 65536 }.isValid())
        assertTrue(profile().apply { password = " pass Ж 🔑 " }.isValid())
    }

    @Test
    fun portableBackupRejectsInvalidCredentialsAndChangedEndpointIdentity() {
        val invalid = profile().apply { password = "" }
        assertFailsWith<IllegalArgumentException> { PortableProfileJson.encode(invalid) }
        val tampered = PortableProfileJson.encode(profile())
        tampered.getJSONObject("values").put("serverAddress", "127.0.0.1")
        assertFailsWith<IllegalArgumentException> { PortableProfileJson.decode(tampered) }
    }
}
