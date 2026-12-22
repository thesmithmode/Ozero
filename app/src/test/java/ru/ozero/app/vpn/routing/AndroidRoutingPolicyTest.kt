package ru.ozero.app.vpn.routing

import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.enginescore.UNKNOWN_ANDROID_PACKAGE
import ru.ozero.shared.routing.RoutingRuleSetFiles
import ru.ozero.shared.routingui.DnsProvider
import ru.ozero.shared.routingui.RemoteRuleSet
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources
import ru.ozero.shared.routingui.RuleSetKind
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AndroidRoutingPolicyTest {
    @TempDir
    lateinit var directory: File

    @Test
    fun `compiles package and block rules without a legacy block outbound`() {
        val group = RoutingGroup(
            id = "apps",
            name = "Apps",
            enabled = true,
            action = RoutingGroupAction.Block,
            sources = RoutingGroupSources(processNames = listOf("org.example.app")),
        )
        val input = """
            {"route":{},"dns":{"servers":[{"type":"local","tag":"dns-local"}],"final":"dns-local"},
            "outbounds":[{"type":"socks","tag":"proxy","server":"example.org"},{"type":"direct","tag":"direct"}]}
        """.trimIndent()
        val result = JSONObject(
            applyAndroidRouting(
                input,
                RoutingConfig(groups = listOf(group), dnsProvider = DnsProvider.QUAD9),
                RoutingRuleSetFiles.None,
                ipv6Enabled = false,
            ),
        )
        val route = result.getJSONObject("route")
        val rules = route.getJSONArray("rules")
        val rejectRules = (0 until rules.length())
            .map(rules::getJSONObject)
            .filter { it.optString("action") == "reject" }
        assertTrue(rejectRules.any { it.optJSONArray("package_name")?.optString(0) == UNKNOWN_ANDROID_PACKAGE })
        assertTrue(rejectRules.any { it.optJSONArray("package_name")?.optString(0) == "org.example.app" })
        assertEquals("ipv4_only", result.getJSONObject("dns").getString("strategy"))
        val bootstrap = result.getJSONArray("outbounds").getJSONObject(0).getJSONObject("domain_resolver")
        assertEquals("dns-local", bootstrap.getString("server"))
        assertEquals("ipv4_only", bootstrap.getString("strategy"))
        assertFalse(
            (0 until result.getJSONArray("outbounds").length()).any {
                result.getJSONArray("outbounds").getJSONObject(it).optString("type") == "block"
            },
        )
    }

    @Test
    fun `package routing cannot be applied in proxy mode or on older Android`() {
        val group = RoutingGroup(
            id = "apps",
            name = "Apps",
            enabled = true,
            action = RoutingGroupAction.Block,
            sources = RoutingGroupSources(processNames = listOf("org.example.app")),
        )
        val config = RoutingConfig(groups = listOf(group))
        validateAndroidRouting(config, proxyMode = false, sdk = 29)
        assertFailsWith<IllegalArgumentException> { validateAndroidRouting(config, proxyMode = true, sdk = 35) }
        assertFailsWith<IllegalArgumentException> { validateAndroidRouting(config, proxyMode = false, sdk = 28) }
        val disabled = config.copy(groups = listOf(group.copy(enabled = false)))
        validateAndroidRouting(disabled, proxyMode = true, sdk = 28)
    }

    @Test
    fun `missing enabled rule sets prevent compilation of the Android policy`() {
        val remote = RemoteRuleSet("example", "https://example.org/rules.srs", RuleSetKind.DOMAIN)
        val group = RoutingGroup(
            id = "remote",
            name = "Remote",
            enabled = true,
            action = RoutingGroupAction.Block,
            sources = RoutingGroupSources(remoteRuleSets = listOf(remote)),
        )
        assertFailsWith<IllegalArgumentException> {
            applyAndroidRouting("{}", RoutingConfig(groups = listOf(group)), RoutingRuleSetFiles.None, true)
        }
    }

    @Test
    fun `invalid rule set is not published and valid cache is reused`() = runTest {
        val remote = RemoteRuleSet("example", "https://example.org/rules.srs", RuleSetKind.DOMAIN)
        val group = RoutingGroup(
            "rules", "Rules", true, RoutingGroupAction.Block,
            RoutingGroupSources(remoteRuleSets = listOf(remote)),
        )
        val config = RoutingConfig(groups = listOf(group))
        val bad = AndroidRuleSetStore(directory) { _, file, _ -> file.writeText("bad!") }
        assertFailsWith<IllegalStateException> { bad.prepare(config) }
        assertEquals(null, bad.remotePath(remote))
        var downloads = 0
        val good = AndroidRuleSetStore(directory) { _, file, _ ->
            downloads++
            file.writeBytes(testRuleSetBytes())
        }
        good.prepare(config)
        good.prepare(config)
        assertEquals(1, downloads)
        assertTrue(File(checkNotNull(good.remotePath(remote))).isFile)
    }
}
