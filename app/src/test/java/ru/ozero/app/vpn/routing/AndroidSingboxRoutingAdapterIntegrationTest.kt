package ru.ozero.app.vpn.routing

import android.app.Application
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import ru.ozero.shared.routing.RoutingConfigCodec
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources
import ru.ozero.singboxconfig.ConfigBuilder
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AndroidSingboxRoutingAdapterIntegrationTest {
    @Test
    fun `adapter applies saved domain policy and rejects application routing in proxy mode`() = runTest {
        val adapter = AndroidSingboxRoutingAdapter(RuntimeEnvironment.getApplication())
        val original = ConfigBuilder.buildLocalSocksBridgeConfig(
            socksPort = 1081,
            listenPort = 1080,
            dnsServers = listOf("https://dns.example/dns-query"),
            ipv6Enabled = false,
        )
        val group = RoutingGroup(
            "blocked", "Blocked", true, RoutingGroupAction.Block,
            RoutingGroupSources(domains = listOf("example.org")),
        )
        val policy = RoutingConfig(groups = listOf(group), privateDirect = false)

        val output = JSONObject(adapter.apply(original, RoutingConfigCodec.toJson(policy), false, true))
        val rules = output.getJSONObject("route").getJSONArray("rules")
        val domainRule = (0 until rules.length()).map(rules::getJSONObject)
            .first { it.optJSONArray("domain")?.optString(0) == "example.org" }
        assertEquals("reject", domainRule.getString("action"))
        assertTrue(
            (0 until rules.length()).map(rules::getJSONObject).any {
                it.optJSONArray("ip_cidr")?.optString(0) == "::/0" && it.optString("action") == "reject"
            },
        )

        val packagePolicy = policy.copy(
            groups = listOf(
                group.copy(
                    sources = RoutingGroupSources(processNames = listOf("org.example.app")),
                ),
            ),
        )
        val packagePolicyJson = RoutingConfigCodec.toJson(packagePolicy)
        val vpnOutput = JSONObject(adapter.apply(original, packagePolicyJson, false, false))
        val vpnRules = vpnOutput.getJSONObject("route").getJSONArray("rules")
        assertTrue(
            (0 until vpnRules.length()).map(vpnRules::getJSONObject).any {
                it.optJSONArray("package_name")?.optString(0) == "org.example.app" &&
                    it.optString("action") == "reject"
            },
        )
        assertFailsWith<IllegalArgumentException> {
            adapter.apply(original, packagePolicyJson, false, true)
        }
    }
}
