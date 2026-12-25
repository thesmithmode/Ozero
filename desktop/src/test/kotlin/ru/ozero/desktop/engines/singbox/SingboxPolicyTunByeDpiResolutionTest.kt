package ru.ozero.desktop.engines.singbox

import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources

internal class SingboxPolicyTunByeDpiResolutionTest {
    private fun target(id: String, portNumber: Int, leaseId: String? = null) =
        object : DesktopPolicyTunOutboundTarget {
            override val engineId = id
            override val upstreamHosts = if (id == "byedpi") emptyList() else listOf("192.0.2.1")
            override val isBridge = false
            override val interfaceName: String? = null
            override val host = "127.0.0.1"
            override val port = portNumber
            override val parentHelperLeaseId: String? = null
            override val linuxByeDpiLeaseId = leaseId
            override fun outboundJson() = JSONObject().put("type", "socks").put("tag", "engine")
                .put("server", host).put("server_port", port)
        }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `marked numeric resolution cannot broaden bypass or follow its selected route`() {
        val primary = target("singbox", 24000)
        val marked = target("byedpi", 24001, "11111111-1111-4111-8111-111111111111")
        val targets = listOf(primary, marked)
        val config = RoutingConfig(
            privateDirect = false,
            groups = listOf(
                RoutingGroup(
                    "blocked", "Blocked", true, RoutingGroupAction.Block,
                    RoutingGroupSources(domains = listOf("blocked.example")),
                ),
                RoutingGroup(
                    "marked", "Marked", true, RoutingGroupAction.engine("byedpi"),
                    RoutingGroupSources(domains = listOf("marked.example")),
                ),
            ),
        )
        val source = SingboxPolicyTunConfig.build(config, primary, targets)
        SingboxPolicyTunConfig.parse(source, primary, targets)
        val baselineRules = JSONObject(source).getJSONObject("route").getJSONArray("rules")
        val rules = (0 until baselineRules.length()).map(baselineRules::getJSONObject)
        val resolveIndex = rules.indexOfFirst { it.optString("action") == "resolve" }
        val blockIndex = rules.indexOfFirst { it.optJSONArray("domain")?.optString(0) == "blocked.example" }
        assertTrue(blockIndex >= 0 && blockIndex < resolveIndex)
        assertEquals("marked.example", rules[resolveIndex].getJSONArray("domain").getString(0))
        assertEquals("route", rules[resolveIndex + 1].getString("action"))

        for (mutation in listOf("missing", "late", "broaden", "wrong-resolver")) {
            val root = JSONObject(source)
            val route = root.getJSONObject("route")
            val original = route.getJSONArray("rules")
            val changed = JSONArray()
            for (index in 0 until original.length()) {
                val rule = original.getJSONObject(index)
                when {
                    index == resolveIndex && mutation == "missing" -> Unit
                    index == resolveIndex && mutation == "late" -> Unit
                    index == resolveIndex && mutation == "broaden" -> {
                        rule.remove("domain")
                        changed.put(rule)
                    }
                    index == resolveIndex && mutation == "wrong-resolver" -> {
                        rule.put("server", "direct-dns")
                        changed.put(rule)
                    }
                    else -> changed.put(rule)
                }
                if (index == resolveIndex + 1 && mutation == "late") {
                    changed.put(original.getJSONObject(resolveIndex))
                }
            }
            route.put("rules", changed)
            assertThrows(IllegalArgumentException::class.java) {
                SingboxPolicyTunConfig.parse(root.toString(), primary, targets)
            }
        }
    }
}
