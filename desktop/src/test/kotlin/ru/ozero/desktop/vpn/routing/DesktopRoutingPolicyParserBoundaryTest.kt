package ru.ozero.desktop.vpn.routing

import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class DesktopRoutingPolicyParserBoundaryTest {
    @Test
    fun `parser canonicalizes international domains and accepts both absolute path forms`() {
        val rule = rule()
            .put("processPaths", JSONArray(listOf("/usr/local/bin/browser", "C:\\Apps\\Browser.exe")))
            .put("domains", JSONArray(listOf("BÜCHER.example")))
            .put("domainSuffixes", JSONArray(listOf("cdn.example.org")))
            .put("ipCidrs", JSONArray(listOf("2001:db8::7/64")))
        val policy = DesktopRoutingPolicyJson.fromJson(policy(rule).toString())
        val parsed = policy.rules.single()

        assertEquals(listOf("/usr/local/bin/browser", "C:\\Apps\\Browser.exe"), parsed.processPaths)
        assertEquals(listOf("xn--bcher-kva.example"), parsed.domains)
        assertEquals(listOf("cdn.example.org"), parsed.domainSuffixes)
        assertEquals(listOf("2001:db8::/64"), parsed.ipCidrs)
    }

    @Test
    fun `parser canonicalizes domain length boundaries and rejects invalid selectors`() {
        val maximumLengthDomain = listOf("a".repeat(63), "b".repeat(63), "c".repeat(63), "d".repeat(61))
            .joinToString(".")
        val validRule = rule()
            .put("domains", JSONArray(listOf("BÜCHER.example", "a".repeat(63) + ".example", maximumLengthDomain)))
            .put("domainSuffixes", JSONArray(listOf("CDN.Example.org")))
        val parsed = DesktopRoutingPolicyJson.fromJson(policy(validRule).toString()).rules.single()

        assertEquals(
            listOf("xn--bcher-kva.example", "${"a".repeat(63)}.example", maximumLengthDomain),
            parsed.domains,
        )
        assertEquals(listOf("cdn.example.org"), parsed.domainSuffixes)

        val tooLongDomain = listOf("a".repeat(63), "b".repeat(63), "c".repeat(63), "d".repeat(62))
            .joinToString(".")
        val invalidDomains = listOf(
            "empty domain" to "",
            "leading dot" to ".example.org",
            "trailing dot" to "example.org.",
            "normalized trailing dot" to "example.org。",
            "surrounding whitespace" to " example.org",
            "overlong label" to "${"a".repeat(64)}.example.org",
            "overlong full name" to tooLongDomain,
            "leading label hyphen" to "-proxy.example.org",
            "trailing label hyphen" to "proxy-.example.org",
            "unsupported punctuation" to "proxy_name.example.org",
            "IP address instead of domain" to "192.0.2.1",
        )

        invalidDomains.forEach { (description, domain) ->
            val invalidRule = rule().put("domains", JSONArray(listOf(domain)))

            assertThrows(
                IllegalArgumentException::class.java,
                { DesktopRoutingPolicyJson.fromJson(policy(invalidRule).toString()) },
                description,
            )
        }
    }

    @Test
    fun `parser rejects invalid selector values and unsupported rule states`() {
        val invalidRules = listOf(
            rule().put("processNames", JSONArray(listOf(" browser.exe"))),
            rule().put("processPaths", JSONArray(listOf("relative/browser.exe"))),
            rule().put("domains", JSONArray(listOf("192.0.2.1"))),
            rule().put("ipCidrs", JSONArray(listOf("192.0.2.1/33"))),
            rule().put("ipCidrs", JSONArray(listOf("example.org/24"))),
            rule().put("matchMode", "UNRECOGNIZED"),
            rule().put("action", "UNRECOGNIZED"),
        )

        invalidRules.forEachIndexed { index, invalidRule ->
            assertThrows(
                IllegalArgumentException::class.java,
                {
                    DesktopRoutingPolicyJson.fromJson(policy(invalidRule).toString())
                },
                "Invalid parser case $index: $invalidRule",
            )
        }
    }

    @Test
    fun `parser accepts priority endpoints and rejects fractional out of policy and out of integer values`() {
        val low = rule().put("priority", 0)
        val high = rule().put("priority", DesktopRoutingPolicyJson.MAX_RULE_PRIORITY)

        assertEquals(0, DesktopRoutingPolicyJson.fromJson(policy(low).toString()).rules.single().priority)
        assertEquals(
            DesktopRoutingPolicyJson.MAX_RULE_PRIORITY,
            DesktopRoutingPolicyJson.fromJson(policy(high).toString()).rules.single().priority,
        )

        val overflowingExponent = 1.toBigDecimal().scaleByPowerOfTen(400)
        val aboveMaximum = DesktopRoutingPolicyJson.MAX_RULE_PRIORITY + 1
        listOf(-1, aboveMaximum, 1.5, 2_147_483_648L, "not-a-number", overflowingExponent)
            .forEach { priority ->
                val invalidRule = rule().put("priority", priority)
                assertThrows(IllegalArgumentException::class.java) {
                    DesktopRoutingPolicyJson.fromJson(policy(invalidRule).toString())
                }
            }
    }

    @Test
    fun `fractional schema versions and priorities cannot round into valid integers`() {
        val source = policy(rule()).toString()
        for ((field, original) in listOf("version" to "2", "priority" to "10")) {
            val marker = "\"$field\":$original"
            for (invalid in listOf("$original.00000000000000000001", "${original}e-400")) {
                val json = source.replace(marker, "\"$field\":$invalid")
                assertThrows(IllegalArgumentException::class.java) { DesktopRoutingPolicyJson.fromJson(json) }
            }
        }
        val integral = source.replace("\"priority\":10", "\"priority\":10.000")
        assertEquals(10, DesktopRoutingPolicyJson.fromJson(integral).rules.single().priority)
    }

    @Test
    fun `serializer refuses a valid policy whose encoded selectors exceed the JSON byte limit`() {
        val maximumPath = "/" + "x".repeat(2_047)
        val policy = DesktopRoutingPolicy(
            defaultAction = DesktopRoutingAction.DIRECT,
            rules = List(DesktopRoutingPolicyJson.MAX_ROUTING_RULES) { index ->
                DesktopRoutingRule(
                    id = "path-$index",
                    priority = 0,
                    enabled = true,
                    processPaths = listOf(maximumPath),
                    action = DesktopRoutingAction.DIRECT,
                )
            },
        )

        assertThrows(IllegalArgumentException::class.java) {
            DesktopRoutingPolicyJson.toJson(policy)
        }
    }

    private fun policy(rule: JSONObject): JSONObject = JSONObject()
        .put("version", DesktopRoutingPolicyJson.SCHEMA_VERSION)
        .put("defaultAction", DesktopRoutingAction.DIRECT.name)
        .put("groups", JSONArray().put(rule))

    private fun rule(): JSONObject = JSONObject()
        .put("id", "browser")
        .put("priority", 10)
        .put("enabled", true)
        .put("processNames", JSONArray(listOf("browser.exe")))
        .put("processPaths", JSONArray())
        .put("domains", JSONArray())
        .put("domainSuffixes", JSONArray())
        .put("ipCidrs", JSONArray())
        .put("action", DesktopRoutingAction.ENGINE.name)
        .put("engineId", "WARP")
        .put("matchMode", DesktopRoutingMatchMode.ALL.name)
}
