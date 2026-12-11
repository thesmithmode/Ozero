package ru.ozero.desktop.settings

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.routing.DesktopRoutingAction
import ru.ozero.desktop.vpn.routing.DesktopRoutingMatchMode
import ru.ozero.desktop.vpn.routing.DesktopRoutingPolicy
import ru.ozero.desktop.vpn.routing.DesktopRoutingPolicyJson
import ru.ozero.desktop.vpn.routing.DesktopRoutingRule
import ru.ozero.shared.routingui.RoutingPolicyActionKind
import ru.ozero.shared.routingui.RoutingPolicyModel
import ru.ozero.shared.routingui.RoutingPolicyRuleModel
import ru.ozero.shared.routingui.RoutingPolicyTarget

class DesktopRoutingPolicyAdapterBranchMatrixTest {
    @Test
    fun `all action kinds map both ways with selected engine identifiers only where supported`() {
        val actionCases = listOf(
            RoutingPolicyActionKind.ENGINE to DesktopRoutingAction.ENGINE,
            RoutingPolicyActionKind.DIRECT to DesktopRoutingAction.DIRECT,
            RoutingPolicyActionKind.BLOCK to DesktopRoutingAction.BLOCK,
        )

        actionCases.forEach { (editorKind, desktopAction) ->
            val editorTarget = RoutingPolicyTarget(
                kind = editorKind,
                engineId = if (editorKind == RoutingPolicyActionKind.ENGINE) "warp" else null,
            )
            val model = RoutingPolicyModel(
                defaultAction = editorTarget,
                rules = listOf(
                    RoutingPolicyRuleModel(
                        id = "rule-${editorKind.name.lowercase()}",
                        priority = editorKind.ordinal,
                        processNames = listOf("${editorKind.name.lowercase()}.exe"),
                        action = editorTarget,
                    ),
                ),
            )

            val desktop = DesktopRoutingPolicyAdapter.fromEditor(model)
            assertEquals(desktopAction, desktop.defaultAction, editorKind.name)
            assertEquals(
                if (editorKind == RoutingPolicyActionKind.ENGINE) "warp" else null,
                desktop.defaultEngineId,
                editorKind.name,
            )
            assertEquals(desktopAction, desktop.rules.single().action, editorKind.name)
            assertEquals(
                if (editorKind == RoutingPolicyActionKind.ENGINE) "warp" else null,
                desktop.rules.single().engineId,
                editorKind.name,
            )

            val roundTripped = DesktopRoutingPolicyAdapter.toEditor(desktop)
            assertEquals(editorTarget, roundTripped.defaultAction, editorKind.name)
            assertEquals(editorTarget, roundTripped.rules.single().action, editorKind.name)
        }
    }

    @Test
    fun `selector and rule metadata survive conversion across every selector family`() {
        val model = RoutingPolicyModel(
            defaultAction = RoutingPolicyTarget(RoutingPolicyActionKind.ENGINE, "masque"),
            rules = listOf(
                RoutingPolicyRuleModel(
                    id = "all-selectors",
                    priority = 100_000,
                    enabled = false,
                    processNames = listOf("browser.exe", "player.exe"),
                    processPaths = listOf("C:\\Apps\\Browser\\browser.exe"),
                    domains = listOf("example.org", "media.example.org"),
                    domainSuffixes = listOf("internal.example.org"),
                    ipCidrs = listOf("192.0.2.0/24", "2001:db8::/32"),
                    action = RoutingPolicyTarget(RoutingPolicyActionKind.ENGINE, "opera"),
                ),
                RoutingPolicyRuleModel(
                    id = "direct",
                    priority = 0,
                    processNames = listOf("updater"),
                    action = RoutingPolicyTarget(RoutingPolicyActionKind.DIRECT),
                ),
                RoutingPolicyRuleModel(
                    id = "blocked",
                    priority = 50,
                    enabled = false,
                    domains = listOf("blocked.example"),
                    action = RoutingPolicyTarget(RoutingPolicyActionKind.BLOCK),
                ),
            ),
        )
        val expectedModes = mapOf(
            "all-selectors" to DesktopRoutingMatchMode.ANY,
            "direct" to DesktopRoutingMatchMode.ALL,
            "blocked" to DesktopRoutingMatchMode.ANY,
        )

        val desktop = DesktopRoutingPolicyAdapter.fromEditor(model, expectedModes)
        assertEquals(expectedModes, DesktopRoutingPolicyAdapter.matchModes(desktop))
        assertEquals(
            desktop,
            DesktopRoutingPolicyAdapter.fromEditor(
                DesktopRoutingPolicyAdapter.toEditor(desktop),
                DesktopRoutingPolicyAdapter.matchModes(desktop),
            ),
        )
    }

    @Test
    fun `missing match modes default to all and unknown match mode keys are ignored`() {
        val model = RoutingPolicyModel(
            rules = listOf(
                RoutingPolicyRuleModel("first", 10, processNames = listOf("first.exe")),
                RoutingPolicyRuleModel("second", 5, processNames = listOf("second.exe")),
            ),
        )
        val converted = DesktopRoutingPolicyAdapter.fromEditor(
            model,
            mapOf(
                "first" to DesktopRoutingMatchMode.ANY,
                "removed-rule" to DesktopRoutingMatchMode.ANY,
            ),
        )

        assertEquals(DesktopRoutingMatchMode.ANY, converted.rules[0].matchMode)
        assertEquals(DesktopRoutingMatchMode.ALL, converted.rules[1].matchMode)
        assertEquals(setOf("first", "second"), DesktopRoutingPolicyAdapter.matchModes(converted).keys)
    }

    @Test
    fun `desktop serialization parser delegates valid policy and rejects invalid payloads`() {
        val expected = DesktopRoutingPolicy(
            defaultAction = DesktopRoutingAction.DIRECT,
            rules = listOf(
                DesktopRoutingRule(
                    id = "only-rule",
                    priority = 9,
                    enabled = true,
                    domains = listOf("example.org"),
                    action = DesktopRoutingAction.BLOCK,
                    matchMode = DesktopRoutingMatchMode.ANY,
                ),
            ),
        )

        assertEquals(expected, DesktopRoutingPolicyAdapter.parse(DesktopRoutingPolicyJson.toJson(expected)))
        listOf("", "not-json", "{}", "{\"version\":99}").forEach { invalid ->
            assertThrows(IllegalArgumentException::class.java) {
                DesktopRoutingPolicyAdapter.parse(invalid)
            }
        }
    }
}
