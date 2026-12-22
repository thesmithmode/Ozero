package ru.ozero.desktop.engines.masque

import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DesktopMasqueProfileParserTest {
    @Test
    fun `required-only and dual-stack endpoint profiles preserve transport availability`() {
        val requiredOnlyJson = baseProfile().toString()
        val requiredOnly = MasqueProfile.parse(requiredOnlyJson)

        assertEquals(requiredOnlyJson, requiredOnly.exportJson())
        assertFalse(requiredOnly.hasIpv6Endpoint(MasqueTransport.H2))
        assertFalse(requiredOnly.hasIpv6Endpoint(MasqueTransport.H3))

        val dualStackJson = baseProfile()
            .put("endpoint_h2_v4", "192.0.2.3")
            .put("endpoint_v6", "2001:db8::3")
            .put("endpoint_h2_v6", "2001:db8::4")
            .toString()
        val dualStack = MasqueProfile.parse(dualStackJson)

        assertEquals(dualStackJson, dualStack.exportJson())
        assertTrue(dualStack.hasIpv6Endpoint(MasqueTransport.H2))
        assertTrue(dualStack.hasIpv6Endpoint(MasqueTransport.H3))
    }

    @Test
    fun `registered profile preserves optional license and rejects non-string licenses`() {
        val registered = baseProfile().put("license", "test-license").toString()
        assertEquals(registered, MasqueProfile.parse(registered).exportJson())
        val invalid = baseProfile().put("license", 123).toString()
        assertThrows(IllegalArgumentException::class.java) { MasqueProfile.parse(invalid) }
    }

    @Test
    fun `profile parser rejects incomplete and unsupported field combinations`() {
        val invalidProfiles = buildList {
            listOf("private_key", "endpoint_pub_key", "endpoint_v4", "ipv4", "ipv6", "id", "access_token")
                .forEach { key -> add(baseProfile().apply { remove(key) }) }
            add(baseProfile().put("private_key", " "))
            add(baseProfile().put("extra", "value"))
            add(baseProfile().put("endpoint_h2_v6", 123))
            add(baseProfile().put("endpoint_v4", "192.0.2.256"))
            add(baseProfile().put("ipv4", "192.0.02.1"))
            add(baseProfile().put("ipv6", "2001:db8:::1"))
            add(baseProfile().put("endpoint_h2_v4", "invalid"))
            add(baseProfile().put("endpoint_v6", "2001:db8:::2"))
            add(baseProfile().put("endpoint_h2_v6", "not-an-ip"))
        }

        invalidProfiles.forEach { json ->
            assertThrows(IllegalArgumentException::class.java) { MasqueProfile.parse(json.toString()) }
        }
        assertThrows(IllegalArgumentException::class.java) { MasqueProfile.parse("") }
        assertThrows(IllegalArgumentException::class.java) {
            MasqueProfile.parse("x".repeat(65_537))
        }
    }

    private fun baseProfile(): JSONObject = JSONObject()
        .put("private_key", "test-private-key")
        .put("endpoint_pub_key", "test-public-key")
        .put("endpoint_v4", "192.0.2.1")
        .put("ipv4", "192.0.2.2")
        .put("ipv6", "2001:db8::1")
        .put("id", "test-account")
        .put("access_token", "test-token")
}
