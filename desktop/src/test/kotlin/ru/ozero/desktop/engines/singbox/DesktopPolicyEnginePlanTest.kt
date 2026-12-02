package ru.ozero.desktop.engines.singbox

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.routing.DesktopRoutingAction
import ru.ozero.desktop.vpn.routing.DesktopRoutingPolicy
import ru.ozero.desktop.vpn.routing.DesktopRoutingRule

class DesktopPolicyEnginePlanTest {
    @Test
    fun `required target ids include active default and enabled engine rules in policy order`() {
        val policy = DesktopRoutingPolicy(
            defaultAction = DesktopRoutingAction.ENGINE,
            defaultEngineId = "singbox",
            rules = listOf(
                rule("opera", DesktopRoutingAction.ENGINE, "opera"),
                rule("disabled", DesktopRoutingAction.ENGINE, "masque", enabled = false),
                rule("direct", DesktopRoutingAction.DIRECT),
                rule("duplicate", DesktopRoutingAction.ENGINE, "singbox"),
                rule("blocked", DesktopRoutingAction.BLOCK),
            ),
        )

        assertEquals(
            linkedSetOf("warp", "singbox", "opera"),
            DesktopPolicyEnginePlan.requiredTargetIds("warp", policy),
        )
    }

    @Test
    fun `configured targets and additional targets use stable factory order`() {
        val configured = DesktopPolicyEnginePlan.configuredProxyTargetIds(
            DesktopProxyTargetAvailability(
                singbox = true,
                byeDpiSingbox = true,
                opera = true,
                masque = true,
                masterDns = true,
            ),
        )

        assertEquals(listOf("singbox", "byedpi-singbox", "opera", "masque", "masterdns"), configured)
        assertEquals(
            listOf("opera", "masque", "masterdns"),
            DesktopPolicyEnginePlan.additionalTargetIds(
                required = linkedSetOf("masterdns", "singbox", "masque", "opera"),
                alreadyPrepared = setOf("singbox"),
                configured = configured,
            ),
        )
    }

    @Test
    fun `empty target plan needs no factories`() {
        assertEquals(
            emptyList<String>(),
            DesktopPolicyEnginePlan.configuredProxyTargetIds(
                DesktopProxyTargetAvailability(),
            )
        )
        assertEquals(
            emptyList<String>(),
            DesktopPolicyEnginePlan.additionalTargetIds(emptySet(), emptySet(), emptyList()),
        )
        assertEquals(
            emptyList<String>(),
            DesktopPolicyEnginePlan.additionalTargetIds(
                required = setOf("singbox"),
                alreadyPrepared = setOf("singbox"),
                configured = emptyList(),
            ),
        )
    }

    @Test
    fun `missing required target and incompatible singbox pair are rejected`() {
        val missing = assertThrows(IllegalArgumentException::class.java) {
            DesktopPolicyEnginePlan.additionalTargetIds(
                required = setOf("unconfigured"),
                alreadyPrepared = emptySet(),
                configured = emptyList(),
            )
        }
        assertEquals(
            "Routing policy references unavailable live targets: unconfigured. " +
                "Only configured SOCKS engines can be started alongside the selected Bridge target.",
            missing.message,
        )

        val conflict = assertThrows(IllegalArgumentException::class.java) {
            DesktopPolicyEnginePlan.additionalTargetIds(
                required = setOf("singbox", "byedpi-singbox"),
                alreadyPrepared = emptySet(),
                configured = listOf("singbox", "byedpi-singbox"),
            )
        }
        assertEquals(
            "The standalone Sing-box profile and ByeDPI → Sing-box chain share a fixed local SOCKS port " +
                "and cannot run together.",
            conflict.message,
        )
    }

    private fun rule(
        id: String,
        action: DesktopRoutingAction,
        engineId: String? = null,
        enabled: Boolean = true,
    ) = DesktopRoutingRule(
        id = id,
        priority = 0,
        enabled = enabled,
        domains = listOf("$id.example"),
        action = action,
        engineId = engineId,
    )
}
