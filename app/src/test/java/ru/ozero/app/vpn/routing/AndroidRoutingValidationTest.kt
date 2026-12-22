package ru.ozero.app.vpn.routing

import org.json.JSONObject
import org.junit.jupiter.api.Test
import ru.ozero.shared.routing.RoutingConfigCodec
import ru.ozero.shared.routing.RoutingRuleSetFiles
import ru.ozero.shared.routingui.DnsProvider
import ru.ozero.shared.routingui.RemoteRuleSet
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources
import ru.ozero.shared.routingui.RuleSetKind
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class AndroidRoutingValidationTest {
    private fun policy(sources: RoutingGroupSources): RoutingConfig =
        RoutingConfig(groups = listOf(RoutingGroup("group", "Group", true, RoutingGroupAction.Block, sources)))

    @Test
    fun `legacy v3 without DNS selection keeps engine DNS`() {
        val json = JSONObject(RoutingConfigCodec.toJson(RoutingConfig())).apply { remove("dnsProvider") }
        assertEquals(DnsProvider.ENGINE, RoutingConfigCodec.fromJson(json.toString()).dnsProvider)
    }

    @Test
    fun `invalid or unsupported policies cannot become defaults`() {
        val json = JSONObject(RoutingConfigCodec.toJson(RoutingConfig()))
        assertFailsWith<IllegalArgumentException> { RoutingConfigCodec.fromJson("{") }
        assertFailsWith<IllegalArgumentException> { RoutingConfigCodec.fromJson(json.put("version", 2).toString()) }
        json.put("version", 3).put("dnsProvider", "UNKNOWN")
        assertFailsWith<IllegalArgumentException> { RoutingConfigCodec.fromJson(json.toString()) }
    }

    @Test
    fun `package routing requires a supported VPN interface and valid names`() {
        val valid = policy(RoutingGroupSources(processNames = listOf("org.example.app")))
        validateAndroidRouting(valid, proxyMode = false, sdk = 29)
        assertFailsWith<IllegalArgumentException> { validateAndroidRouting(valid, proxyMode = true, sdk = 29) }
        assertFailsWith<IllegalArgumentException> { validateAndroidRouting(valid, proxyMode = false, sdk = 28) }
        val invalid = policy(RoutingGroupSources(processNames = listOf("not a package")))
        assertFailsWith<IllegalArgumentException> { validateAndroidRouting(invalid, proxyMode = false, sdk = 29) }
    }

    @Test
    fun `unsupported selectors and missing rule sets fail closed`() {
        val input = """{"route":{},"dns":{"servers":[],"final":"none"},"outbounds":[]}"""
        val sources = listOf(
            RoutingGroupSources(processPaths = listOf("/usr/bin/app")),
            RoutingGroupSources(userIds = listOf(1000)),
            RoutingGroupSources(ruleSets = listOf("geoip:telegram")),
        )
        for (source in sources) {
            assertFailsWith<IllegalArgumentException> {
                applyAndroidRouting(input, policy(source), RoutingRuleSetFiles.None, ipv6Enabled = true)
            }
        }
        assertFailsWith<IllegalArgumentException> {
            validateAndroidRouting(RoutingConfig(finalAction = RoutingGroupAction.engine("OTHER")), false, 29)
        }
    }

    @Test
    fun `a missing set cannot be hidden by another available selector`() {
        val remote = RemoteRuleSet("missing", "https://example.org/missing.srs", RuleSetKind.DOMAIN)
        val policy = policy(
            RoutingGroupSources(domains = listOf("example.org"), remoteRuleSets = listOf(remote)),
        )
        val input = """{"route":{},"dns":{"servers":[]},"outbounds":[]}"""
        assertFailsWith<IllegalArgumentException> {
            applyAndroidRouting(input, policy, RoutingRuleSetFiles.None, ipv6Enabled = true)
        }
        val disabled = policy.copy(groups = policy.groups.map { it.copy(enabled = false) })
        validateAndroidRouting(disabled, proxyMode = true, sdk = 28)
    }

    @Test
    fun `unavailable group engines are rejected before rule compilation`() {
        val group = RoutingGroup(
            "foreign", "Foreign", true, RoutingGroupAction.engine("OTHER"),
            RoutingGroupSources(domains = listOf("example.org")),
        )
        assertFailsWith<IllegalArgumentException> {
            validateAndroidRouting(RoutingConfig(groups = listOf(group)), proxyMode = false, sdk = 35)
        }
        validateAndroidRouting(RoutingConfig(groups = listOf(group.copy(enabled = false))), false, 35)
    }
}
