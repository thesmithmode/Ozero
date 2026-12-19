package ru.ozero.desktop.vpn.routing

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class DesktopRoutingPolicyCompilerMatrixTest {
    @Test
    fun `clearing selectors after validation cannot turn a direct rule into a catch all`() {
        for (mode in DesktopRoutingMatchMode.entries) {
            val names = mutableListOf("browser")
            val rule = DesktopRoutingRule(
                id = "browser",
                priority = 1,
                enabled = true,
                processNames = names,
                action = DesktopRoutingAction.DIRECT,
                matchMode = mode,
            )
            val policy = DesktopRoutingPolicy(DesktopRoutingAction.BLOCK, listOf(rule))
            names.clear()

            assertThrows(IllegalArgumentException::class.java) {
                DesktopRoutingPolicySingboxCompiler.compile(policy, DesktopRoutingEngineOutbound("engine"))
            }
        }
    }

    @Test
    fun `ALL and ANY selector modes compile every selector family with bridge resolution`() {
        val selectors = mapOf(
            "process_name" to listOf("browser.exe"),
            "process_path" to listOf("/opt/browser"),
            "domain" to listOf("example.org"),
            "domain_suffix" to listOf(".media.example.org"),
            "ip_cidr" to listOf("192.0.2.0/24", "2001:db8::/32"),
        )
        val engine = DesktopRoutingEngineOutbound("bridge-warp", isBridge = true)
        val mappings = mapOf("WARP" to engine)

        listOf(DesktopRoutingMatchMode.ALL, DesktopRoutingMatchMode.ANY).forEach { mode ->
            val compiled = DesktopRoutingPolicySingboxCompiler.compile(
                policy = DesktopRoutingPolicy(
                    defaultAction = DesktopRoutingAction.BLOCK,
                    rules = listOf(
                        DesktopRoutingRule(
                            id = "selector-matrix",
                            priority = 10,
                            enabled = true,
                            processNames = selectors.getValue("process_name"),
                            processPaths = selectors.getValue("process_path"),
                            domains = selectors.getValue("domain"),
                            domainSuffixes = listOf("media.example.org"),
                            ipCidrs = selectors.getValue("ip_cidr"),
                            action = DesktopRoutingAction.ENGINE,
                            engineId = "WARP",
                            matchMode = mode,
                        ),
                    ),
                ),
                activeEngine = DesktopRoutingEngineOutbound("active-vpn"),
                engineOutbounds = mappings,
                resolveServerTag = "real-dns",
            )
            val selectorsCompiled = if (mode == DesktopRoutingMatchMode.ALL) {
                listOf(compiled.getJSONObject(1))
            } else {
                (1 until compiled.length() - 1).map(compiled::getJSONObject)
            }

            assertEquals("resolve", compiled.getJSONObject(0).getString("action"))
            assertEquals("real-dns", compiled.getJSONObject(0).getString("server"))
            assertEquals(if (mode == DesktopRoutingMatchMode.ALL) 3 else 7, compiled.length())
            assertEquals(
                selectors.keys,
                selectorsCompiled.flatMap { selector ->
                    selectors.keys.filter(selector::has)
                }.toSet(),
            )
            selectorsCompiled.forEach { selector ->
                assertEquals("bridge-warp", selector.getString("outbound"))
                assertEquals(
                    "bridge-warp",
                    selector.getJSONArray("preferred_by").getString(0),
                )
            }
            assertEquals("block", compiled.getJSONObject(compiled.length() - 1).getString("outbound"))
        }
    }

    @Test
    fun `compiler rejects malformed engine mappings and missing selected outbounds`() {
        val policy = DesktopRoutingPolicy(
            defaultAction = DesktopRoutingAction.ENGINE,
            rules = emptyList(),
            defaultEngineId = "WARP",
        )
        val validActive = DesktopRoutingEngineOutbound("active")

        assertThrows(IllegalArgumentException::class.java) {
            DesktopRoutingPolicySingboxCompiler.compile(
                policy,
                validActive,
                engineOutbounds = mapOf("bad id" to DesktopRoutingEngineOutbound("mapped")),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            DesktopRoutingPolicySingboxCompiler.compile(
                policy,
                validActive,
                engineOutbounds = mapOf("WARP" to DesktopRoutingEngineOutbound("bad tag")),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            DesktopRoutingPolicySingboxCompiler.compile(policy, validActive)
        }
        assertThrows(IllegalArgumentException::class.java) {
            DesktopRoutingPolicySingboxCompiler.compile(
                DesktopRoutingPolicy(DesktopRoutingAction.DIRECT, emptyList()),
                validActive,
                directOutboundTag = "invalid tag",
            )
        }
    }
}
