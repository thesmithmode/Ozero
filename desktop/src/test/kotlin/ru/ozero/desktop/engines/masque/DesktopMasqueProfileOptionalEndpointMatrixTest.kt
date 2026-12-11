package ru.ozero.desktop.engines.masque

import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DesktopMasqueProfileOptionalEndpointMatrixTest {
    @Test
    fun `optional endpoint fields accept only strings when present`() {
        val invalidValues = listOf(1, false, JSONObject(), JSONArray(), JSONObject.NULL)
        val optionalFields = listOf("endpoint_v6", "endpoint_h2_v4", "endpoint_h2_v6")

        optionalFields.forEach { field ->
            invalidValues.forEach { value ->
                assertThrows(IllegalArgumentException::class.java) {
                    MasqueProfile.parse(baseProfile().put(field, value).toString())
                }
            }
        }
    }

    @Test
    fun `empty optional endpoint strings remain absent for both transports`() {
        val profile = MasqueProfile.parse(
            baseProfile()
                .put("endpoint_v6", "")
                .put("endpoint_h2_v4", "")
                .put("endpoint_h2_v6", "")
                .toString(),
        )

        assertFalse(profile.hasIpv6Endpoint(MasqueTransport.H3))
        assertFalse(profile.hasIpv6Endpoint(MasqueTransport.H2))
    }

    @Test
    fun `each transport reports only its own optional IPv6 endpoint`() {
        val h3Only = MasqueProfile.parse(baseProfile().put("endpoint_v6", "2001:DB8::8").toString())
        val h2Only = MasqueProfile.parse(baseProfile().put("endpoint_h2_v6", "::1").toString())
        val dualTransport = MasqueProfile.parse(
            baseProfile()
                .put("endpoint_v6", "2001:db8::8")
                .put("endpoint_h2_v6", "2001:db8::9")
                .toString(),
        )

        assertTrue(h3Only.hasIpv6Endpoint(MasqueTransport.H3))
        assertFalse(h3Only.hasIpv6Endpoint(MasqueTransport.H2))
        assertFalse(h2Only.hasIpv6Endpoint(MasqueTransport.H3))
        assertTrue(h2Only.hasIpv6Endpoint(MasqueTransport.H2))
        assertTrue(dualTransport.hasIpv6Endpoint(MasqueTransport.H3))
        assertTrue(dualTransport.hasIpv6Endpoint(MasqueTransport.H2))
    }

    @Test
    fun `optional IPv4 and IPv6 endpoints reject malformed and scoped forms`() {
        val invalidEndpoints = listOf(
            "endpoint_v6" to listOf("2001:db8:::1", "fe80::1%12", "192.0.2.1", "[2001:db8::1]"),
            "endpoint_h2_v4" to listOf("192.0.2", "192.0.2.01", "256.0.2.1", "192.0.2.1:443"),
            "endpoint_h2_v6" to listOf("2001:db8:::2", "fe80::2%Ethernet", "192.0.2.2", "[::1]"),
        )

        invalidEndpoints.forEach { (field, values) ->
            values.forEach { value ->
                assertThrows(IllegalArgumentException::class.java) {
                    MasqueProfile.parse(baseProfile().put(field, value).toString())
                }
            }
        }
    }

    @Test
    fun `IPv4 endpoint boundaries and IPv6 compressed forms are accepted`() {
        val profile = MasqueProfile.parse(
            baseProfile()
                .put("endpoint_h2_v4", "0.0.0.0")
                .put("endpoint_v6", "::")
                .put("endpoint_h2_v6", "2001:DB8:0:0::1")
                .toString(),
        )

        assertTrue(profile.hasIpv6Endpoint(MasqueTransport.H3))
        assertTrue(profile.hasIpv6Endpoint(MasqueTransport.H2))
    }

    private fun baseProfile(): JSONObject = JSONObject()
        .put("private_key", "private")
        .put("endpoint_pub_key", "public")
        .put("endpoint_v4", "192.0.2.1")
        .put("ipv4", "192.0.2.2")
        .put("ipv6", "2001:db8::1")
        .put("id", "account")
        .put("access_token", "token")
}
