package ru.ozero.desktop

import java.nio.file.Path
import java.util.Base64
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.engines.singbox.BundledSingboxRuntime
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.engines.singbox.createDesktopSingboxAutomaticPlan
import ru.ozero.desktop.settings.DesktopSubscriptionClient
import ru.ozero.desktop.settings.DesktopSubscriptionGroup
import ru.ozero.desktop.settings.DesktopSubscriptionRefreshException
import ru.ozero.desktop.settings.DesktopSubscriptionStore
import ru.ozero.desktop.settings.importDesktopManualSingboxGroup

internal class DesktopEnterpriseVpnProfileTest : MainDesktopActionFixture() {
    private val ike = """
        {"endpoints":[{"type":"ikev2-client","server":"1.1.1.1","server_port":500,
        "remote_id":"vpn.example.org","username":"user","password":"private-token"}]}
    """.trimIndent()
    private val openConnect = """
        {"endpoints":[{"type":"openconnect","server":"https://1.1.1.1:443","tls":{"server_name":"vpn.example.org"},
        "username":"user","password":"private-token"}]}
    """.trimIndent()

    @Test
    fun `manual catalogue persists only one validated endpoint and cannot become a subscription or auto candidate`(
        @TempDir directory: Path,
    ) {
        for (text in listOf(ike, openConnect)) {
            val store = DesktopSubscriptionStore(directory.resolve("profiles.json"))
            val groups = importDesktopManualSingboxGroup(store, emptyList(), "Office", text)
            val group = store.load().single()
            assertEquals(groups.single(), group)
            val saved = group.profiles.single()
            assertEquals(setOf("endpoints"), JSONObject(saved.profileJson).keySet())
            val profile = SingboxDesktopProfile.parse(saved.profileJson)
            assertTrue(profile.isEnterpriseVpn)
            assertEquals(listOf("1.1.1.1"), profile.upstreamHosts)
            assertFalse(profile.toString().contains("private-token"))
            assertThrows(IllegalArgumentException::class.java) {
                store.validateForBackup(listOf(group.copy(url = "https://vpn.example.org/sub")))
            }
            assertThrows(IllegalArgumentException::class.java) {
                createDesktopSingboxAutomaticPlan(groups, emptyList(), false)
            }
            assertThrows(IllegalArgumentException::class.java) {
                createDesktopSingboxAutomaticPlan(groups, listOf(saved.id), false)
            }
        }
    }

    @Test
    fun `full native config cannot smuggle an unmanaged endpoint through the old inspector`() {
        val inbound = JSONObject("""{"type":"socks","listen":"127.0.0.1","listen_port":10818}""")
        for (source in listOf(ike, openConnect)) {
            val raw = JSONObject(source)
                .put("inbounds", JSONArray().put(inbound))
                .put("outbounds", JSONArray().put(JSONObject().put("type", "direct")))
            val endpoint = raw.getJSONArray("endpoints").getJSONObject(0)
            endpoint.put("private_key_path", "secret.pem")
            val disguised = JSONObject()
                .put("inbounds", JSONArray().put(inbound))
                .put("outbounds", JSONArray().put(JSONObject(endpoint.toString()).put("server", "1.1.1.1")))
            val rejected = listOf(
                raw.toString(),
                disguised.toString(),
                source.replace("1.1.1.1", "127.0.0.1"),
                source.replace("1.1.1.1", "169.254.169.254"),
                source.replace("1.1.1.1", "192.168.0.2"),
            )
            for (bad in rejected) {
                val failure = assertThrows(IllegalArgumentException::class.java) { SingboxDesktopProfile.parse(bad) }
                assertFalse(failure.message.orEmpty().contains("private-token"))
            }
        }
    }

    @Test
    fun `manual endpoint never participates in auto engines chains or additional policy targets`() {
        with(desktop) {
            profile = SingboxDesktopProfile.parse(ike)
            val prefs = userPreferences.copy(
                manualEngineId = "SINGBOX",
                singboxAutoSelect = false,
                desktopProxyChainEnabled = false,
                singboxChainProfileIds = emptyList(),
            )
            userPreferences = prefs
            assertEquals(profile, resolveConfiguredSingbox().getOrThrow())
            assertTrue(resolveConfiguredSingbox(requireChainConfig = true).isFailure)
            assertThrows(IllegalArgumentException::class.java) {
                configuredProxyTargetFactories(setOf("singbox"), emptySet(), false)
            }
            for (invalid in listOf(
                prefs.copy(manualEngineId = null),
                prefs.copy(desktopProxyChainEnabled = true),
                prefs.copy(singboxChainProfileIds = listOf("wrapper")),
            )) {
                userPreferences = invalid
                assertTrue(resolveConfiguredSingbox().isFailure)
            }
        }
    }

    @Test
    fun `proxy-only profiles require manual selection and cannot create a tunnel engine`(@TempDir directory: Path) {
        val psiphon = """{"type":"psiphon","PropagationChannelId":"channel","SponsorId":"sponsor",""" +
            """"TargetServerEntry":"${"ab".repeat(16)}"}"""
        val runtime = BundledSingboxRuntime(directory.resolve("missing"), directory)
        with(desktop) {
            val prefs = userPreferences.copy(
                manualEngineId = "SINGBOX",
                singboxAutoSelect = false,
                desktopProxyChainEnabled = false,
                singboxChainProfileIds = emptyList(),
            )
            for (source in listOf("""{"type":"tor","port":9050}""", psiphon)) {
                profile = SingboxDesktopProfile.parse(source)
                userPreferences = prefs
                val selected = resolveConfiguredSingbox().getOrThrow()
                assertEquals(profile, selected)
                assertTrue(selected.isLocalProxy)
                assertThrows(IllegalArgumentException::class.java) { runtime.createEngine(selected) }
                assertTrue(resolveConfiguredSingbox(requireChainConfig = true).isFailure)
                for (invalid in listOf(
                    prefs.copy(manualEngineId = null),
                    prefs.copy(desktopProxyChainEnabled = true),
                    prefs.copy(singboxChainProfileIds = listOf("wrapper")),
                )) {
                    userPreferences = invalid
                    assertTrue(resolveConfiguredSingbox().isFailure)
                }
            }
        }
    }

    @Test
    fun `subscription cannot supply a manual profile even through base64`() {
        MockWebServer().use { server ->
            server.start()
            val group = DesktopSubscriptionGroup(id = "sub-a", name = "Office", url = server.url("/sub").toString())
            val psiphon = """{"type":"psiphon","PropagationChannelId":"channel","SponsorId":"sponsor",""" +
                """"TargetServerEntry":"${"ab".repeat(16)}"}"""
            for (body in listOf(ike, openConnect, """{"type":"tor","port":9050}""", psiphon)) {
                assertTrue(SingboxDesktopProfile.parse(body).manualOnly)
                for (encoded in listOf(body, Base64.getEncoder().encodeToString(body.toByteArray()))) {
                    server.enqueue(MockResponse().setBody(encoded))
                    val failure = assertThrows(DesktopSubscriptionRefreshException::class.java) {
                        DesktopSubscriptionClient().refresh(group)
                    }
                    assertEquals("no_profiles", failure.errorCode)
                }
            }
        }
    }
}
