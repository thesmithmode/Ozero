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
                gfVpn = true,
            ),
        )

        assertEquals(listOf("singbox", "byedpi-singbox", "opera", "masque", "gfvpn"), configured)
        assertEquals(
            listOf("opera", "masque", "gfvpn"),
            DesktopPolicyEnginePlan.additionalTargetIds(
                required = linkedSetOf("singbox", "gfvpn", "masque", "opera"),
                alreadyPrepared = setOf("singbox"),
                configured = configured,
            ),
        )
    }

    @Test
    fun `standalone marked ByeDPI can share native and SOCKS targets but not another marked chain`() {
        val configured = DesktopPolicyEnginePlan.configuredProxyTargetIds(
            DesktopProxyTargetAvailability(byeDpi = true, singbox = true, byeDpiSingbox = true),
        ) + "warp"
        assertEquals(
            listOf("singbox", "byedpi", "warp"),
            DesktopPolicyEnginePlan.additionalTargetIds(setOf("singbox", "byedpi", "warp"), emptySet(), configured),
        )
        assertThrows(IllegalArgumentException::class.java) {
            DesktopPolicyEnginePlan.additionalTargetIds(setOf("byedpi"), setOf("byedpi-singbox"), configured)
        }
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
                "Configure the referenced engine before connecting.",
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

    @Test
    fun `required target set ignores direct block disabled and missing-engine rules`() {
        val policy = DesktopRoutingPolicy(
            defaultAction = DesktopRoutingAction.DIRECT,
            rules = listOf(
                rule("direct", DesktopRoutingAction.DIRECT),
                rule("block", DesktopRoutingAction.BLOCK),
                rule("disabled", DesktopRoutingAction.ENGINE, "disabled-engine", enabled = false),
                rule("missing-engine", DesktopRoutingAction.ENGINE),
            ),
        )

        assertEquals(setOf("active"), DesktopPolicyEnginePlan.requiredTargetIds("active", policy))
        assertEquals(
            setOf("active"),
            DesktopPolicyEnginePlan.requiredTargetIds(
                "active",
                DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, emptyList()),
            ),
        )
    }

    @Test
    fun `availability matrix keeps the declared order for each configured proxy target`() {
        val cases = listOf(
            DesktopProxyTargetAvailability(singbox = true) to listOf("singbox"),
            DesktopProxyTargetAvailability(byeDpiSingbox = true) to listOf("byedpi-singbox"),
            DesktopProxyTargetAvailability(opera = true) to listOf("opera"),
            DesktopProxyTargetAvailability(masque = true) to listOf("masque"),
            DesktopProxyTargetAvailability(gfVpn = true) to listOf("gfvpn"),
        )

        cases.forEach { (availability, expected) ->
            assertEquals(expected, DesktopPolicyEnginePlan.configuredProxyTargetIds(availability))
        }
    }

    @Test
    fun `additional targets reject both prepared and required fixed-port conflicts`() {
        listOf(
            setOf("singbox") to setOf("byedpi-singbox"),
            setOf("byedpi-singbox") to setOf("singbox"),
        ).forEach { (required, prepared) ->
            assertThrows(IllegalArgumentException::class.java) {
                DesktopPolicyEnginePlan.additionalTargetIds(
                    required,
                    prepared,
                    listOf("singbox", "byedpi-singbox"),
                )
            }
        }
    }

    @Test
    fun `missing required target diagnostics sort every unavailable id`() {
        val failure = assertThrows(IllegalArgumentException::class.java) {
            DesktopPolicyEnginePlan.additionalTargetIds(
                required = setOf("zeta", "alpha", "already"),
                alreadyPrepared = setOf("already"),
                configured = emptyList(),
            )
        }

        assertEquals(
            "Routing policy references unavailable live targets: alpha, zeta. " +
                "Configure the referenced engine before connecting.",
            failure.message,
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
