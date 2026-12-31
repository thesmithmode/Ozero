package ru.ozero.desktop.settings

import java.util.Base64
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.gfvpn.ImportedXhttpXrayConfig
import ru.ozero.desktop.vpn.core.SocksCredentials

class DesktopSubscriptionXhttpRefreshTest {
    @Test
    fun `refresh preserves changed reality parameters through xray config`() {
        val server = MockWebServer()
        server.start()
        try {
            val id = "b831381d-6324-4d53-ad4f-8cda48b30811"
            val encoder = Base64.getUrlEncoder().withoutPadding()
            val firstKey = encoder.encodeToString(ByteArray(32) { 1 })
            val secondKey = encoder.encodeToString(ByteArray(32) { 2 })
            val base = "vless://$id@node.example:443?type=xhttp&security=reality"
            server.enqueue(
                MockResponse().setBody(
                    "$base&sni=first.example&fp=chrome&pbk=$firstKey&sid=abcd&path=%2Ffirst&mode=auto#First",
                ),
            )
            server.enqueue(
                MockResponse().setBody(
                    "$base&sni=second.example&fp=firefox&pbk=$secondKey&sid=1234&path=%2Fsecond&mode=stream-one#Second",
                ),
            )
            val client = DesktopSubscriptionClient()
            val group = DesktopSubscriptionGroup(id = "sub-reality", name = "Test", url = server.url("/sub").toString())
            val first = client.refresh(group, now = 100L)
            val refreshed = client.refresh(first, now = 200L)
            listOf(
                Triple(first, listOf("first.example", "chrome", firstKey, "abcd", "/first", "auto"), "First"),
                Triple(
                    refreshed,
                    listOf("second.example", "firefox", secondKey, "1234", "/second", "stream-one"),
                    "Second",
                ),
            ).forEach { (snapshot, expected, name) ->
                val profile = snapshot.profiles.single()
                assertEquals(name, profile.name)
                val bean = requireNotNull(profile.importedXhttpBean())
                assertFalse(bean.allowInsecure)
                val config = JSONObject(ImportedXhttpXrayConfig.build(bean, 12345, SocksCredentials("user", "secret")))
                val outbound = config.getJSONArray("outbounds").getJSONObject(0)
                val serverConfig = outbound.getJSONObject("settings").getJSONArray("vnext").getJSONObject(0)
                assertEquals("node.example", serverConfig.getString("address"))
                assertEquals(443, serverConfig.getInt("port"))
                assertEquals(id, serverConfig.getJSONArray("users").getJSONObject(0).getString("id"))
                val stream = outbound.getJSONObject("streamSettings")
                assertEquals("xhttp", stream.getString("network"))
                assertEquals("reality", stream.getString("security"))
                val reality = stream.getJSONObject("realitySettings")
                assertEquals(expected[0], reality.getString("serverName"))
                assertEquals(expected[1], reality.getString("fingerprint"))
                assertEquals(expected[2], reality.getString("publicKey"))
                assertEquals(expected[3], reality.getString("shortId"))
                assertFalse(reality.optBoolean("allowInsecure", false))
                val xhttp = stream.getJSONObject("xhttpSettings")
                assertEquals(expected[4], xhttp.getString("path"))
                assertEquals(expected[5], xhttp.getString("mode"))
            }
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `refresh retains valid mixed profiles and stable distinct xhttp identities`() {
        val server = MockWebServer()
        server.start()
        try {
            val base = "vless://b831381d-6324-4d53-ad4f-8cda48b30811@node.example:443"
            val ordinary = "$base?encryption=none&security=tls#Ordinary"
            val first = "$base?type=xhttp&security=tls&path=%2Fa#First"
            val second = "$base?type=splithttp&security=tls&path=%2Fb#Second"
            val invalid = "$base?type=xhttp&security=tls&mode=unsupported#Invalid"
            val mixed = listOf(ordinary, first, invalid, second)
            server.enqueue(MockResponse().setBody(mixed.joinToString("\n")))
            server.enqueue(MockResponse().setBody(mixed.joinToString("\n").replace("#First", "#Renamed")))
            server.enqueue(MockResponse().setBody(invalid))
            val group = DesktopSubscriptionGroup(id = "sub-a", name = "Test", url = server.url("/sub").toString())
            val client = DesktopSubscriptionClient()
            val initial = client.refresh(group, now = 100L)
            assertEquals(listOf("Ordinary", "First", "Second"), initial.profiles.map { it.name })
            assertNull(initial.profiles[0].importedXhttpJson)
            assertNotNull(initial.profiles[1].importedXhttpBean())
            assertNotNull(initial.profiles[2].importedXhttpBean())
            assertNotEquals(initial.profiles[1].id, initial.profiles[2].id)
            val renamed = client.refresh(initial, now = 200L)
            assertEquals(listOf("Ordinary", "Renamed", "Second"), renamed.profiles.map { it.name })
            assertEquals(initial.profiles.map { it.id }, renamed.profiles.map { it.id })
            val failure = assertThrows(DesktopSubscriptionRefreshException::class.java) {
                client.refresh(renamed, now = 300L)
            }
            assertEquals("no_profiles", failure.errorCode)
            assertEquals(listOf("Ordinary", "Renamed", "Second"), renamed.profiles.map { it.name })
        } finally {
            server.shutdown()
        }
    }
}
