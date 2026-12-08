package ru.ozero.desktop.vpn.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DesktopRouteConflictPromptTest {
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
