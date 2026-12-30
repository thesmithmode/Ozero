package ru.ozero.app.vpn.routing

import org.junit.jupiter.api.Test
import ru.ozero.app.ui.splittunnel.RoutingImportError
import ru.ozero.app.ui.splittunnel.RoutingImportResult
import ru.ozero.app.ui.splittunnel.parseAndroidRoutingImport
import ru.ozero.shared.routing.RoutingConfigCodec
import ru.ozero.shared.routing.RoutingConfigSingboxCompiler
import ru.ozero.shared.routing.RoutingEngineOutbound
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources
import kotlin.test.assertEquals
import kotlin.test.assertIs

class AndroidRoutingImportCompilerTest {
    @Test
    fun `import preserves ordered rules when compiled for Android`() {
        val config = RoutingConfig(
            groups = listOf(
                RoutingGroup(
                    "block",
                    "Block",
                    true,
                    RoutingGroupAction.Block,
                    RoutingGroupSources(domains = listOf("blocked.example")),
                ),
                RoutingGroup(
                    "direct",
                    "Direct",
                    true,
                    RoutingGroupAction.Direct,
                    RoutingGroupSources(processNames = listOf("org.example.app")),
                ),
            ),
            finalAction = RoutingGroupAction.Auto,
            privateDirect = false,
        )
        val json = RoutingConfigCodec.toJson(config)
        assertEquals(RoutingImportResult.Rejected(RoutingImportError.UNSUPPORTED), parseAndroidRoutingImport(json, 28))
        val accepted = assertIs<RoutingImportResult.Accepted>(parseAndroidRoutingImport(json, 29))
        assertEquals(config, accepted.config)
        val compiled = RoutingConfigSingboxCompiler.compile(
            accepted.config,
            RoutingEngineOutbound("tunnel"),
            fakeipServerTag = "fakeip",
            directDnsServerTag = "dns-direct",
            android = true,
        )
        val rules = compiled.routeRules
        assertEquals(3, rules.length())
        assertEquals("blocked.example", rules.getJSONObject(0).getJSONArray("domain").getString(0))
        assertEquals("block", rules.getJSONObject(0).getString("outbound"))
        assertEquals("org.example.app", rules.getJSONObject(1).getJSONArray("package_name").getString(0))
        assertEquals("direct", rules.getJSONObject(1).getString("outbound"))
        assertEquals("tunnel", rules.getJSONObject(2).getString("outbound"))
    }
}
