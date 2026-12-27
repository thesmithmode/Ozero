package ru.ozero.singboxsubscription.parser

import java.util.Base64
import org.json.JSONObject
import org.junit.jupiter.api.Test
import ru.ozero.singboxconfig.EnterpriseVpnConfig
import ru.ozero.singboxfmt.EnterpriseVpnBean
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EnterpriseVpnParserTest {
    private val ike = """
        {"type":"ikev2-client","tag":"Office","server":"192.0.2.1","server_port":500,
         "remote_id":"vpn.example.org","username":"identity","password":"p\"ass\\word"}
    """.trimIndent()
    private val open = """
        {"type":"openconnect","server":"https://198.51.100.2:8443","tls":{"server_name":"vpn.example.org"},
         "username":"identity","password":"p\"ass\\word"}
    """.trimIndent()

    private fun profile(endpoint: String) = """{"endpoints":[$endpoint]}"""

    @Test
    fun manualJsonPreservesEndpointIdentityAndEscapedSecrets() {
        for ((type, endpoint) in mapOf("ikev2" to ike, "openconnect" to open)) {
            val parsed = assertIs<EnterpriseVpnBean>(RawShareLinksParser.parse(profile(endpoint)).single())
            assertEquals(type, parsed.protocol)
            assertEquals(if (type == "ikev2") "Office" else "OpenConnect", parsed.name)
            assertEquals(if (type == "ikev2") "192.0.2.1" else "198.51.100.2", parsed.serverAddress)
            assertEquals(if (type == "ikev2") 500 else 8443, parsed.serverPort)
            assertEquals("vpn.example.org", parsed.serverName)
            assertEquals("identity", parsed.username)
            assertEquals("p\"ass\\word", parsed.password)
            val stored = EnterpriseVpnConfig.profile(parsed)
            val restored = assertNotNull(EnterpriseVpnParser.parse(stored))
            assertEquals(stored, EnterpriseVpnConfig.profile(restored))
        }
    }

    @Test
    fun internalHealthCheckIsValidatedAndSurvivesProfileRoundTrip() {
        val input = """{"endpoints":[$ike],"health_check_url":"https://intranet.example/generate_204"}"""
        val parsed = assertNotNull(EnterpriseVpnParser.parse(input))
        assertEquals("https://intranet.example/generate_204", parsed.healthCheckUrl)
        val stored = EnterpriseVpnConfig.profile(parsed)
        assertEquals(parsed.healthCheckUrl, assertNotNull(EnterpriseVpnParser.parse(stored)).healthCheckUrl)
        for (url in listOf(
            "http://intranet.example/generate_204", "https://user@intranet.example/generate_204",
            "https://intranet.example/", "https://intranet.example/generate_204?x=1",
            "https://intranet.example/generate_204#fragment", "https://intranet.example:0/generate_204",
        )) {
            assertNull(EnterpriseVpnParser.parse(input.replace(parsed.healthCheckUrl, url)), url)
        }
        assertNull(EnterpriseVpnParser.parse(input.dropLast(1) + ",\"health_check_url\":\"https://a/generate_204\"}"))
        assertNull(
            EnterpriseVpnParser.parse(profile(ike.dropLast(1) + ",\"health_check_url\":\"https://a/generate_204\"}")),
        )
    }

    @Test
    fun escapedJsonKeysAndValuesCannotBeReinterpretedAsSubscriptionLinks() {
        val embeddedLink = "user trojan://secret@example.org:443 "
        val input = profile(ike.replace("identity", embeddedLink))
            .replace("endpoints", "end\\u0070oints")
            .replace("ikev2-client", "ik\\u0065v2-client")
        val vpn = assertIs<EnterpriseVpnBean>(RawShareLinksParser.parse(input).single())
        assertEquals(embeddedLink, vpn.username)
        assertTrue(RawShareLinksParser.parseSubscription(input).isEmpty())
    }

    @Test
    fun unrelatedEndpointsAndNamesDoNotHideExistingProxyOutbounds() {
        val input = """
            {"endpoints":[{"type":"wireguard"}],"outbounds":[{"type":"trojan","tag":"openconnect",
            "server":"example.org","server_port":443,"password":"password"}]}
        """.trimIndent()
        assertEquals("openconnect", RawShareLinksParser.parse(input).single().name)
        assertEquals("openconnect", RawShareLinksParser.parseSubscription(input).single().name)
    }

    @Test
    fun subscriptionAndBase64ImportNeverAdmitManualProfiles() {
        for (input in listOf(profile(ike), profile(open))) {
            assertTrue(RawShareLinksParser.parseSubscription(input).isEmpty())
            assertTrue(Base64BundleParser.parse(Base64.getEncoder().encodeToString(input.toByteArray())).isEmpty())
        }
    }

    @Test
    fun additionalSectionsOrMultipleEndpointsInvalidateTheWholeInput() {
        val outbound = """{"type":"trojan","server":"example.org","server_port":443,"password":"password"}"""
        for (input in listOf(
            """{"outbounds":[$outbound],"endpoints":[$ike]}""",
            """{"endpoints":[$open],"route":{"final":"direct"}}""",
            """{"endpoints":[$ike],"endpoints":[$open]}""",
            """{"endpoints":[]}""", """{"endpoints":$ike}""", profile("$ike,$open"),
            profile(ike) + " {}", profile(ike) + "\nss://example", profile(ike) + " ".repeat(20_000),
            profile(ike.replace("500", "500,\"server_port\":4500")),
            profile(ike.replace("500", "500,\"server_\\u0070ort\":4500")),
            profile(ike.replace("\"server\"", "server")),
            profile(ike.replace("500", "/* comment */500")),
            profile(ike.replace("identity", "bad\\x20escape")),
            profile(open.replace("identity", "identity trojan://secret@example.org:443 ")).dropLast(1),
        )) {
            assertNull(EnterpriseVpnParser.parse(input))
            assertTrue(RawShareLinksParser.parse(input).isEmpty())
        }
    }

    @Test
    fun unknownOptionsPathsAndAlternativeAuthenticationAreRejected() {
        for (raw in listOf(ike, open)) {
            for (name in listOf(
                "system", "name", "script", "certificate_path", "client_key", "pre_shared_key",
                "protect_path", "bind_interface", "detour", "csd", "hip", "cookie", "token", "allow_insecure_crypto",
            )) {
                val input = profile(JSONObject(raw).put(name, true).toString())
                assertNull(EnterpriseVpnParser.parse(input), name)
            }
        }
        val tlsFields = listOf(
            "enabled", "insecure", "system_trust_disabled", "client_key_path", "certificate_authority",
        )
        for (field in tlsFields) {
            val value = JSONObject(open)
            value.getJSONObject("tls").put(field, true)
            assertNull(EnterpriseVpnParser.parse(profile(value.toString())), field)
        }
    }

    @Test
    fun credentialsAndPortsAreNotCoercedAndServerUrlsCannotCarryOtherData() {
        for (field in listOf("type", "username", "password", "server", "remote_id", "tag")) {
            for (value in listOf(1, false, JSONObject.NULL, JSONObject())) {
                assertNull(EnterpriseVpnParser.parse(profile(JSONObject(ike).put(field, value).toString())))
            }
        }
        for (port in listOf("0", "65536", "500.0", "null", "\"500\"", "false", "0500", "5e2")) {
            assertNull(EnterpriseVpnParser.parse(profile(ike.replace("500", port))), port)
        }
        for (url in listOf(
            "http://192.0.2.1", "https://vpn.example.org", "https://user@192.0.2.1", "https://192.0.2.1/other",
            "https://192.0.2.1?query", "https://192.0.2.1#", "https://192.0.2.1:0", "https://192.0.2.1:65536",
        )) {
            assertNull(EnterpriseVpnParser.parse(profile(JSONObject(open).put("server", url).toString())), url)
        }
        val defaultPort = assertNotNull(EnterpriseVpnParser.parse(profile(open.replace(":8443", ""))))
        assertEquals(443, defaultPort.serverPort)
        assertNull(EnterpriseVpnParser.parse(profile(open.replace("openconnect", "ikev2-client"))))
        assertNull(EnterpriseVpnParser.parse(profile(ike.replace("ikev2-client", "ikev2-server"))))
        assertNull(EnterpriseVpnParser.parse(profile(ike.replace("identity", " "))))
    }
}
