package ru.ozero.app.vpn.routing

import org.junit.jupiter.api.Test
import ru.ozero.shared.routing.RoutingConfigSingboxCompiler
import ru.ozero.shared.routing.RoutingEngineOutbound
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingDnsMode
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AndroidRoutingDnsPriorityTest {
    private val privateDomain = RoutingGroup(
        "private", "Private", true, RoutingGroupAction.Auto,
        RoutingGroupSources(domains = listOf("private.example.org")),
        dnsMode = RoutingDnsMode.TUNNEL,
    )
    private val portBlock = RoutingGroup(
        "restricted", "Restricted", true, RoutingGroupAction.Block,
        RoutingGroupSources(ports = listOf(443)),
    )
    private val bypass = RoutingGroup(
        "public", "Public", true, RoutingGroupAction.Direct,
        RoutingGroupSources(domainSuffixes = listOf("example.org")),
    )

    @Test
    fun `a port restriction keeps earlier protected DNS and bars later direct DNS including the default`() {
        val result = compile(privateDomain, portBlock, bypass)
        val rules = result.dnsRules
        assertEquals(2, rules.length())
        assertEquals("private.example.org", rules.getJSONObject(0).getJSONArray("domain").getString(0))
        assertEquals("secure", rules.getJSONObject(0).getString("server"))
        assertEquals("fake", rules.getJSONObject(1).getString("server"))
        assertFalse(rules.getJSONObject(1).has("domain_suffix"))
        assertFalse(result.usesDirectDns)
    }

    @Test
    fun `disabling a restriction restores direct fallback without overriding the more specific private name`() {
        val result = compile(privateDomain, portBlock.copy(enabled = false), bypass)
        val rules = result.dnsRules
        assertEquals(3, rules.length())
        assertEquals("secure", rules.getJSONObject(0).getString("server"))
        assertEquals("example.org", rules.getJSONObject(1).getJSONArray("domain_suffix").getString(0))
        assertEquals("local", rules.getJSONObject(1).getString("server"))
        assertEquals("local", rules.getJSONObject(2).getString("server"))
        assertTrue(result.usesDirectDns)
    }

    @Test
    fun `a later restriction cannot erase an earlier explicit direct exception`() {
        val result = compile(bypass, portBlock)
        val rules = result.dnsRules
        assertEquals(2, rules.length())
        assertEquals("example.org", rules.getJSONObject(0).getJSONArray("domain_suffix").getString(0))
        assertEquals("local", rules.getJSONObject(0).getString("server"))
        assertEquals("fake", rules.getJSONObject(1).getString("server"))
        assertTrue(result.usesDirectDns)
    }

    @Test
    fun `explicit protected DNS cannot silently fall back to the direct default with an unusable resolver`() {
        for (resolver in listOf(null, "", "bad tag")) {
            assertFailsWith<IllegalArgumentException> { compile(privateDomain, resolver = resolver) }
        }
        val rules = compile(privateDomain.copy(enabled = false), resolver = null).dnsRules
        assertEquals(1, rules.length())
        assertEquals("local", rules.getJSONObject(0).getString("server"))
    }

    private fun compile(vararg groups: RoutingGroup, resolver: String? = "secure") =
        RoutingConfigSingboxCompiler.compile(
            RoutingConfig(groups = groups.toList(), finalAction = RoutingGroupAction.Direct, privateDirect = false),
            RoutingEngineOutbound("vpn"),
            fakeipServerTag = "fake",
            directDnsServerTag = "local",
            resolveServerTag = resolver,
            android = true,
        )
}
