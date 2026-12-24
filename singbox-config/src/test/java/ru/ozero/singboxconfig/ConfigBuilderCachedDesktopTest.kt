package ru.ozero.singboxconfig

import org.json.JSONObject
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ConfigBuilderCachedDesktopTest {
    @Test
    fun `cached auto preserves URLTest order wrappers and guarded DNS route`() {
        val wrapper = JSONObject()
            .put("type", "socks").put("tag", "chain-0")
            .put("server", "127.0.0.1").put("server_port", 1080).toString()
        val candidates = List(2) { candidate(it, tag = "proxy-$it", detour = "chain-0") }
        val json = JSONObject(
            ConfigBuilder.buildCachedAutoProxyConfig(candidates, listOf(wrapper), 2080, ipv6Enabled = false),
        )
        val outbounds = json.getJSONArray("outbounds")
        val auto = outbounds.getJSONObject(0)
        assertEquals("urltest", auto.getString("type"))
        assertEquals("proxy", auto.getString("tag"))
        assertEquals(listOf("proxy-0", "proxy-1"), (0 until 2).map { auto.getJSONArray("outbounds").getString(it) })
        assertTrue(auto.getBoolean("interrupt_exist_connections"))
        assertEquals("chain-0", outbounds.getJSONObject(1).getString("tag"))
        assertEquals("chain-0", outbounds.getJSONObject(2).getString("detour"))
        assertEquals("proxy-1", outbounds.getJSONObject(3).getString("tag"))
        assertEquals(2080, json.getJSONArray("inbounds").getJSONObject(0).getInt("listen_port"))
        assertEquals("proxy", json.getJSONObject("route").getString("final"))
        val dns = json.getJSONObject("dns")
        assertEquals("ipv4_only", dns.getString("strategy"))
        assertTrue(
            (0 until dns.getJSONArray("servers").length()).any {
                dns.getJSONArray("servers").getJSONObject(it).optString("detour") == "proxy"
            }
        )

        val maximum = List(50) { candidate(it, tag = "proxy-$it") }
        val maximumConfig = JSONObject(ConfigBuilder.buildCachedAutoProxyConfig(maximum, emptyList(), 2080, true))
        assertEquals(50, maximumConfig.getJSONArray("outbounds").getJSONObject(0).getJSONArray("outbounds").length())
        assertFalse(maximumConfig.getJSONObject("dns").has("strategy"))
    }

    @Test
    fun `cached auto rejects no targets excessive targets and oversized native configuration`() {
        for (candidates in listOf(
            emptyList(), List(51) { candidate(it, "proxy-$it") },
            listOf(oversizedCandidate("proxy-0"))
        )) {
            assertFailsWith<IllegalArgumentException> {
                ConfigBuilder.buildCachedAutoProxyConfig(candidates, emptyList(), 2080, true)
            }
        }
    }

    @Test
    fun `cached Auto budget matches exact native configuration bytes with UTF8 wrappers and variable candidate tags`() {
        val wrappers = listOf(JSONObject(candidate(0, "ozero-chain-0")).put("server", "bücher.example").toString())
        for (ipv6 in listOf(false, true)) {
            val budget = ConfigBuilder.cachedAutoProxyCandidateBudgets(wrappers, 2080, ipv6)
            for (count in listOf(1, 10, 50)) {
                val candidates = List(count) { candidate(it, "proxy-$it") }.toMutableList()
                val used = candidates.sumOf { it.toByteArray(Charsets.UTF_8).size.toLong() }
                val pad = (budget[count] - used).toInt()
                val enlarged = JSONObject(candidates[0])
                enlarged.put("server", enlarged.getString("server") + "a".repeat(pad))
                candidates[0] = enlarged.toString()
                val atLimit = ConfigBuilder.buildCachedAutoProxyConfig(candidates, wrappers, 2080, ipv6)
                assertEquals(512 * 1024, atLimit.toByteArray(Charsets.UTF_8).size)
                enlarged.put("server", enlarged.getString("server") + "a")
                candidates[0] = enlarged.toString()
                assertFailsWith<IllegalArgumentException> {
                    ConfigBuilder.buildCachedAutoProxyConfig(candidates, wrappers, 2080, ipv6)
                }
            }
        }
    }

    @Test
    fun `cached probes bind each authenticated local port to precisely its own cached target`() {
        val candidates = List(2) { candidate(it, "probe-out-$it") }
        val username = "a".repeat(254) + "-"
        val password = "secret_test-123"
        for (ipv6 in listOf(false, true)) {
            val ports = listOf(1, 65535)
            val json = JSONObject(ConfigBuilder.buildCachedProbeConfig(candidates, ports, ipv6, username, password))
            val inbounds = json.getJSONArray("inbounds")
            val outbounds = json.getJSONArray("outbounds")
            val rules = json.getJSONObject("route").getJSONArray("rules")
            assertEquals(2, inbounds.length())
            for (index in ports.indices) {
                val inbound = inbounds.getJSONObject(index)
                val outbound = outbounds.getJSONObject(index)
                val user = inbound.getJSONArray("users")
                assertEquals(1, user.length())
                assertEquals("127.0.0.1", inbound.getString("listen"))
                assertEquals(ports[index], inbound.getInt("listen_port"))
                assertEquals("probe-in-$index", inbound.getString("tag"))
                assertEquals(username, user.getJSONObject(0).getString("username"))
                assertEquals(password, user.getJSONObject(0).getString("password"))
                assertEquals("probe-out-$index", outbound.getString("tag"))
                assertEquals("edge-$index.example", outbound.getString("server"))
                val route = rules.getJSONObject(index + 2)
                assertEquals("probe-in-$index", route.getJSONArray("inbound").getString(0))
                assertEquals("probe-out-$index", route.getString("outbound"))
            }
            assertEquals("reject", rules.getJSONObject(rules.length() - 1).getString("action"))
            assertEquals(!ipv6, json.getJSONObject("dns").has("strategy"))
        }
        val maximum = List(50) { candidate(it, "probe-out-$it") }
        val config = JSONObject(
            ConfigBuilder.buildCachedProbeConfig(maximum, (10000..10049).toList(), true, "user", "password"),
        )
        assertEquals(50, config.getJSONArray("inbounds").length())
    }

    @Test
    fun `cached probes reject invalid authentication conflicting endpoints and excessive data`() {
        val target = candidate(0, "probe-out-0")
        val validPorts = listOf(2080)
        val invalidCredential = listOf("", "two words", "quote\"", "x".repeat(256))
        for (credential in invalidCredential) {
            assertFailsWith<IllegalArgumentException> {
                ConfigBuilder.buildCachedProbeConfig(listOf(target), validPorts, true, credential, "password")
            }
            assertFailsWith<IllegalArgumentException> {
                ConfigBuilder.buildCachedProbeConfig(listOf(target), validPorts, true, "user", credential)
            }
        }
        val badConfigurations = listOf(
            emptyList<String>() to emptyList(),
            List(51) { candidate(it, "probe-out-$it") } to (2000..2050).toList(),
            listOf(target) to listOf(2080, 2081),
            listOf(target) to listOf(0),
            listOf(target) to listOf(65536),
            listOf(target, candidate(1, "probe-out-1")) to listOf(2080, 2080),
            listOf(oversizedCandidate("probe-out-0")) to validPorts,
        )
        for ((targets, ports) in badConfigurations) {
            assertFailsWith<IllegalArgumentException> {
                ConfigBuilder.buildCachedProbeConfig(targets, ports, true, "user", "password")
            }
        }
    }

    private fun candidate(index: Int, tag: String, detour: String? = null): String = JSONObject()
        .put("type", "vless").put("tag", tag).put("server", "edge-$index.example").put("server_port", 443)
        .put("uuid", "00000000-0000-0000-0000-${index.toString().padStart(12, '0')}")
        .apply { detour?.let { put("detour", it) } }.toString()

    private fun oversizedCandidate(tag: String): String = JSONObject(candidate(0, tag))
        .put("server", "x".repeat(512 * 1024)).toString()
}
