package ru.ozero.app.vpn.routing

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.hasAnySibling
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.shared.routing.RoutingConfigCodec
import ru.ozero.shared.routing.RoutingPolicyDefaults
import ru.ozero.shared.routing.defaultRoutingActionLabel
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources
import ru.ozero.singboxconfig.ConfigBuilder
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AndroidRoutingDefaultsAdapterComposeTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun defaultsFlowThroughSavedPolicyToOrderedAndroidRulesAndDns() {
        val domain = RoutingGroup(
            "domain", "Domain", true, RoutingGroupAction.Block,
            RoutingGroupSources(domains = listOf("example.org")),
        )
        val network = RoutingGroup(
            "network", "Network", true, RoutingGroupAction.Block,
            RoutingGroupSources(ipCidrs = listOf("192.0.2.0/24")),
        )
        val config = mutableStateOf(RoutingConfig(groups = listOf(domain, network), privateDirect = false))
        compose.setContent {
            OzeroTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    RoutingPolicyDefaults(
                        config = config.value, engines = emptyList(), directAllowed = true,
                        actionLabel = ::defaultRoutingActionLabel, privateLabel = "Private networks",
                        onFinalAction = { config.value = config.value.copy(finalAction = it) },
                        onDnsProvider = { config.value = config.value.copy(dnsProvider = it) },
                        onPrivateDirect = { config.value = config.value.copy(privateDirect = it) },
                    )
                }
            }
        }
        compose.onNodeWithText("Напрямую").performScrollTo().performClick()
        compose.onNodeWithTag("routing_dns_provider_google").performScrollTo().performClick()
        compose.onNode(isToggleable() and hasAnySibling(hasText("Private networks")))
            .performScrollTo().performClick()
        val first = compile(config.value, ipv6 = false, proxy = true)
        val route = first.getJSONObject("route")
        val rules = route.getJSONArray("rules").objects()
        val domainIndex = rules.indexOfFirst { it.optJSONArray("domain")?.optString(0) == "example.org" }
        val resolveIndex = rules.indexOfFirst { it.optString("action") == "resolve" }
        val networkIndex = rules.indexOfFirst { it.optJSONArray("ip_cidr")?.optString(0) == "192.0.2.0/24" }
        val privateIndex = rules.indexOfFirst { it.optBoolean("ip_is_private") }
        assertTrue(domainIndex >= 0 && domainIndex < resolveIndex && resolveIndex < networkIndex)
        assertTrue(networkIndex < privateIndex)
        assertEquals("reject", rules[domainIndex].getString("action"))
        assertEquals("reject", rules[networkIndex].getString("action"))
        assertEquals("direct", rules[privateIndex].getString("outbound"))
        assertEquals("direct", route.getString("final"))
        val dns = first.getJSONObject("dns")
        val tunnel = dns.getJSONArray("servers").objects().single { it.optString("tag") == "ozero-tunnel-dns" }
        assertEquals("8.8.8.8", tunnel.getString("server"))
        assertEquals("proxy", tunnel.getString("detour"))
        assertEquals("AAAA", dns.getJSONArray("rules").getJSONObject(0).getString("query_type"))

        compose.onNodeWithText("Блокировать").performScrollTo().performClick()
        compose.onNode(isToggleable() and hasAnySibling(hasText("Private networks")))
            .performScrollTo().performClick()
        val second = compile(config.value, ipv6 = true, proxy = true)
        val secondRules = second.getJSONObject("route").getJSONArray("rules").objects()
        assertFalse(secondRules.any { it.optBoolean("ip_is_private") })
        assertFalse(secondRules.any { it.optJSONArray("ip_cidr")?.optString(0) == "::/0" })
        assertEquals("reject", secondRules.last().getString("action"))
        assertEquals("proxy", second.getJSONObject("route").getString("final"))
        assertFalse(second.getJSONObject("dns").has("strategy"))
    }

    @Test
    fun disabledPackageRuleCanBeSavedInProxyModeButEnablingItFailsClosed() {
        val group = RoutingGroup(
            "apps", "Apps", false, RoutingGroupAction.Block,
            RoutingGroupSources(processNames = listOf("org.example.app")),
        )
        val config = RoutingConfig(groups = listOf(group), privateDirect = false)
        val allowed = compile(config, ipv6 = true, proxy = true)
        assertFalse(allowed.getJSONObject("route").getBoolean("find_process"))
        assertFalse(allowed.getJSONObject("route").getJSONArray("rules").objects().any { it.has("package_name") })
        val error = assertFailsWith<IllegalArgumentException> {
            compile(config.copy(groups = listOf(group.copy(enabled = true))), ipv6 = true, proxy = true)
        }
        assertEquals("Application routing requires Android 10 or newer and a VPN interface", error.message)
    }

    private fun compile(config: RoutingConfig, ipv6: Boolean, proxy: Boolean): JSONObject = runBlocking {
        val input = ConfigBuilder.buildLocalSocksBridgeConfig(
            socksPort = 1081, listenPort = 1080, dnsServers = listOf("https://dns.example/dns-query"),
            ipv6Enabled = ipv6,
        )
        val adapter = AndroidSingboxRoutingAdapter(RuntimeEnvironment.getApplication())
        JSONObject(adapter.apply(input, RoutingConfigCodec.toJson(config), ipv6, proxy))
    }

    private fun JSONArray.objects(): List<JSONObject> = (0 until length()).map(::getJSONObject)
}
