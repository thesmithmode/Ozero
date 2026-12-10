package ru.ozero.desktop.vpn.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DesktopRouteConflictPromptTest {
    @Test
    fun `prompt is absent unless conflict interface and recognized handover manager are present`() {
        val routeConflict = DesktopEngineStartOutcome.Failed(
            cleanupComplete = true,
            message = "route conflict",
            errorCode = "ROUTE_CONFLICT",
            conflictInterface = "wg0",
            handoverManager = "network-manager",
        )

        assertNull(desktopRouteConflictPrompt("warp", routeConflict.copy(conflictInterface = null)))
        assertNull(desktopRouteConflictPrompt("warp", routeConflict.copy(handoverManager = null)))
        assertNull(desktopRouteConflictPrompt("warp", routeConflict.copy(errorCode = "OTHER")))
    }

    @Test
    fun `supported wire managers map to stable display labels and missing owners are omitted`() {
        val labels = mapOf(
            "network-manager" to "NetworkManager",
            "systemd-openvpn" to "systemd/OpenVPN",
            "systemd-wg-quick" to "systemd/wg-quick",
        )

        labels.forEach { (wireValue, label) ->
            val prompt = requireNotNull(
                desktopRouteConflictPrompt(
                    "singbox",
                    DesktopEngineStartOutcome.Failed(
                        cleanupComplete = true,
                        message = "conflict",
                        errorCode = "ROUTE_CONFLICT",
                        conflictInterface = "vpn0",
                        handoverManager = wireValue,
                    ),
                ),
            )

            assertTrue(desktopRouteConflictInstructions(prompt).contains(label))
            assertFalse(desktopRouteConflictTitle(prompt).contains("владелец:"))
        }
    }

    @Test
    fun `foreign route conflict gives actionable interface owner guidance without handover`() {
        val outcome = DesktopEngineStartOutcome.Failed(
            cleanupComplete = true,
            message = "route conflict",
            errorCode = "ROUTE_CONFLICT",
            conflictInterface = "tailscale0",
            conflictOwner = "tailscaled",
        )

        assertNull(desktopRouteConflictPrompt("warp", outcome))
        assertNull(
            desktopRouteConflictPrompt(
                "warp",
                outcome.copy(handoverManager = "unsupported-manager"),
            ),
        )
    }

    @Test
    fun `confirmed supported owner creates explicit handover prompt`() {
        val outcome = DesktopEngineStartOutcome.Failed(
            cleanupComplete = true,
            message = "route conflict",
            errorCode = "ROUTE_CONFLICT",
            conflictInterface = "wg0",
            conflictOwner = "wireguard",
            handoverManager = "systemd-wg-quick",
        )
        val prompt = desktopRouteConflictPrompt("warp", outcome)

        assertEquals("wg0", prompt?.interfaceName)
        assertEquals("wireguard", prompt?.ownerName)
        assertTrue(desktopRouteConflictTitle(requireNotNull(prompt)).contains("wg0"))
        assertTrue(desktopRouteConflictInstructions(requireNotNull(prompt)).contains("systemd/wg-quick"))
    }
}
