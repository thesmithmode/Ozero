package ru.ozero.desktop.engines.masque

import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DesktopMasqueProfileBoundaryTest {
    @Test
    fun `profile byte limit accepts exact UTF8 boundary and rejects one byte over`() {
        val emptyToken = baseProfile().put("access_token", "")
        val overhead = emptyToken.toString().toByteArray(Charsets.UTF_8).size
        val exact = baseProfile().put("access_token", "x".repeat(65_536 - overhead)).toString()
        val oversized = baseProfile().put("access_token", "é".repeat((65_537 - overhead + 1) / 2)).toString()

        assertEquals(65_536, exact.toByteArray(Charsets.UTF_8).size)
        assertTrue(MasqueProfile.parse(exact).exportJson().isNotEmpty())
        assertTrue(oversized.toByteArray(Charsets.UTF_8).size > 65_536)
        assertThrows(IllegalArgumentException::class.java) { MasqueProfile.parse(oversized) }
    }

    @Test
    fun `profile serialization redacts credentials and empty endpoint values remain unavailable`() {
        val profile = baseProfile()
            .put("endpoint_v6", "")
            .put("endpoint_h2_v4", "192.0.2.3")
            .put("endpoint_h2_v6", "")
            .let { MasqueProfile.parse(it.toString()) }

        assertEquals("MasqueProfile(***)", profile.toString())
        assertFalse(profile.toString().contains("test-private-key"))
        assertFalse(profile.hasIpv6Endpoint(MasqueTransport.H3))
        assertFalse(profile.hasIpv6Endpoint(MasqueTransport.H2))
        assertTrue(profile.exportJson().contains("test-access-token"))
    }

    @Test
    fun `address fields reject noncanonical IPv4 forms and nonaddress IPv6 values`() {
        val invalidProfiles = listOf(
            baseProfile().put("endpoint_v4", "192.0.2"),
            baseProfile().put("endpoint_v4", "192.0.2.01"),
            baseProfile().put("ipv4", "256.0.2.1"),
            baseProfile().put("ipv6", "2001:db8::1%eth0"),
            baseProfile().put("endpoint_h2_v4", "192.0.2.1:443"),
            baseProfile().put("endpoint_v6", "not::an::ipv6::address"),
        )

        invalidProfiles.forEach { profile ->
            assertThrows(IllegalArgumentException::class.java) { MasqueProfile.parse(profile.toString()) }
        }
    }

    @Test
    fun `profile parser rejects valid JSON values that are not objects`() {
        listOf("null", "[]", "true", "42", "\"profile\"").forEach { json ->
            assertThrows(IllegalArgumentException::class.java) { MasqueProfile.parse(json) }
        }
    }

    private fun baseProfile(): JSONObject = JSONObject()
        .put("private_key", "test-private-key")
        .put("endpoint_pub_key", "test-public-key")
        .put("endpoint_v4", "192.0.2.1")
        .put("ipv4", "192.0.2.2")
        .put("ipv6", "2001:db8::1")
        .put("id", "test-account")
        .put("access_token", "test-access-token")
}
