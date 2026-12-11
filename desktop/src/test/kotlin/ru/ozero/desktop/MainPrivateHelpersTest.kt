package ru.ozero.desktop

import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.settings.DesktopTrafficSessionPhase
import ru.ozero.desktop.vpn.core.DesktopVpnController

class MainPrivateHelpersTest {
    @Test
    fun `traffic session phase maps every controller state`() {
        val cases = mapOf(
            DesktopVpnController.State.ACTIVE_UNVERIFIED to DesktopTrafficSessionPhase.ACTIVE,
            DesktopVpnController.State.VERIFIED to DesktopTrafficSessionPhase.ACTIVE,
            DesktopVpnController.State.STOPPING to DesktopTrafficSessionPhase.STOPPING,
            DesktopVpnController.State.STOPPED to DesktopTrafficSessionPhase.STOPPED,
            DesktopVpnController.State.FAILED to DesktopTrafficSessionPhase.FAILED,
            DesktopVpnController.State.STARTING to DesktopTrafficSessionPhase.STARTING,
        )

        cases.forEach { (state, expected) ->
            assertEquals(expected, invokeMainHelper("trafficSessionPhase", state))
        }
    }

    @Test
    fun `MasterDNS helper strips only a single numeric port suffix`() {
        val cases = mapOf(
            "resolver.example:443" to "resolver.example",
            "resolver.example:tls" to "resolver.example:tls",
            "resolver.example:443:extra" to "resolver.example:443:extra",
            "[2001:db8::1]:443" to "[2001:db8::1]:443",
            "192.0.2.1:53" to "192.0.2.1",
            "resolver.example:0" to "resolver.example",
            "resolver.example:-1" to "resolver.example:-1",
            "resolver.example: 443" to "resolver.example: 443",
            "resolver.example:53 " to "resolver.example:53 ",
            "resolver.example" to "resolver.example",
            "resolver.example:" to "resolver.example",
        )

        cases.forEach { (input, expected) ->
            assertEquals(expected, invokeMainHelper("masterDnsResolverHost", input))
        }
    }

    @Test
    fun `sing box selection id is stable across source ordering and excludes unrelated profile text`() {
        val first = profile(1080, listOf("alpha.example", "beta.example"), metadata = "one")
        val reordered = profile(1080, listOf("beta.example", "alpha.example"), metadata = "two")

        val firstId = selectionId(first)

        assertEquals(firstId, selectionId(first))
        assertEquals(firstId, selectionId(reordered))
        assertTrue(firstId.matches(Regex("sb-[0-9a-f]{48}")))
        assertEquals(51, firstId.length)
    }

    @Test
    fun `sing box selection id changes with listen port or upstream identity`() {
        val baseline = selectionId(profile(1080, listOf("alpha.example")))

        assertNotEquals(baseline, selectionId(profile(1081, listOf("alpha.example"))))
        assertNotEquals(baseline, selectionId(profile(1080, listOf("beta.example"))))
    }

    private fun profile(port: Int, upstreams: List<String>, metadata: String = ""): SingboxDesktopProfile {
        val inbounds = JSONArray().put(
            JSONObject()
                .put("type", "socks")
                .put("listen", "127.0.0.1")
                .put("listen_port", port),
        )
        val outbounds = JSONArray().apply {
            upstreams.forEach { host ->
                put(JSONObject().put("type", "socks").put("server", host).put("server_port", 443))
            }
        }
        return SingboxDesktopProfile.parse(
            JSONObject()
                .put("metadata", metadata)
                .put("inbounds", inbounds)
                .put("outbounds", outbounds)
                .toString(),
        )
    }

    private fun selectionId(profile: SingboxDesktopProfile): String =
        invokeMainHelper("desktopSelectionId", profile) as String

    private fun invokeMainHelper(name: String, argument: Any): Any? {
        val owner = Class.forName("ru.ozero.desktop.MainKt")
        val method = owner.declaredMethods.single { it.name == name }
        method.isAccessible = true
        return method.invoke(null, argument)
    }
}
