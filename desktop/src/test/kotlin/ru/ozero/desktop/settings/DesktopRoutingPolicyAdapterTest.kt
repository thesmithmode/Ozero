package ru.ozero.desktop.settings

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.routing.DesktopRoutingAction
import ru.ozero.desktop.vpn.routing.DesktopRoutingMatchMode
import ru.ozero.desktop.vpn.routing.DesktopRoutingPolicy
import ru.ozero.desktop.vpn.routing.DesktopRoutingRule

class DesktopRoutingPolicyAdapterTest {
    @Test
    fun `shared editor model round trips desktop policy without changing rule data`() {
        val source = DesktopRoutingPolicy(
            defaultAction = DesktopRoutingAction.ENGINE,
            defaultEngineId = "masque",
            rules = listOf(
                DesktopRoutingRule(
                    id = "browser-rule",
                    priority = 17,
                    enabled = true,
                    processNames = listOf("browser.exe"),
                    processPaths = listOf("/opt/browser/browser"),
                    domains = listOf("example.com"),
                    domainSuffixes = listOf("internal.example"),
                    ipCidrs = listOf("192.0.2.0/24"),
                    action = DesktopRoutingAction.ENGINE,
                    engineId = "opera",
                ),
                DesktopRoutingRule(
                    id = "block-rule",
                    priority = 3,
                    enabled = false,
                    domains = listOf("blocked.example"),
                    action = DesktopRoutingAction.BLOCK,
                    matchMode = DesktopRoutingMatchMode.ANY,
                ),
                DesktopRoutingRule(
                    id = "direct-rule",
                    priority = 9,
                    enabled = true,
                    processNames = listOf("updater"),
                    action = DesktopRoutingAction.DIRECT,
                ),
            ),
        )

        val editor = DesktopRoutingPolicyAdapter.toEditor(source)

        assertEquals(
            source,
            DesktopRoutingPolicyAdapter.fromEditor(editor, DesktopRoutingPolicyAdapter.matchModes(source)),
        )
    }
}
