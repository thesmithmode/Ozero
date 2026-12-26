package ru.ozero.desktop.vpn.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import ru.ozero.desktop.DesktopVpnRouteOwner

class DesktopRouteConflictPromptTest {
    @Test
    @EnabledOnOs(OS.LINUX)
    fun `all eight engines admit only an identified Karing route`() {
        val route = DesktopVpnRouteOwner("tun0", "tun0", 7)
        val engines = listOf("WARP", "FPTN", "URNETWORK", "SINGBOX", "BYEDPI", "OPERA", "MASQUE", "GFVPN")
        for (engine in engines) {
            val prompt = DesktopRouteConflictPrompt(
                engine, "tun0", "karing", DesktopVpnHandoverManager.KARING, route, 1,
            )
            assertTrue(prompt.canAutomaticallyHandover, engine)
            assertTrue(desktopRouteConflictInstructions(prompt).contains("после вашего согласия"))
            assertFalse(prompt.copy(ownerName = "other").canAutomaticallyHandover, engine)
            assertFalse(prompt.copy(observedRoute = null).canAutomaticallyHandover, engine)
            assertFalse(prompt.copy(observedRoute = route.copy(interfaceIndex = 0)).canAutomaticallyHandover, engine)
            val replaced = prompt.copy(observedRoute = route.copy(interfaceName = "other"))
            assertFalse(replaced.canAutomaticallyHandover, engine)
        }
        val unknown = DesktopRouteConflictPrompt(
            "OTHER", "tun0", "karing", DesktopVpnHandoverManager.KARING, route, 1,
        )
        assertFalse(unknown.canAutomaticallyHandover)
    }

    @Test
    fun `native engines without Linux identity propagation retain manual retry`() {
        val platform = System.getProperty("os.name")
        val linux = platform.startsWith("Linux", ignoreCase = true)
        val windows = platform.startsWith("Windows", ignoreCase = true)
        for (engine in listOf("FPTN", "URNETWORK", "BYEDPI", "TGWSS")) {
            val prompt = DesktopRouteConflictPrompt(
                engineId = engine,
                interfaceName = "tun0",
                ownerName = "Office",
                handoverManager = DesktopVpnHandoverManager.NETWORK_MANAGER,
                observedRoute = DesktopVpnRouteOwner("tun0", "Office", 7),
                observedRouteCount = 1,
            )
            if (windows) {
                assertTrue(prompt.canAutomaticallyHandover, engine)
            } else {
                assertFalse(prompt.canAutomaticallyHandover, engine)
                if (linux) assertTrue(desktopRouteConflictInstructions(prompt).contains("не будет отключать"))
            }
        }
    }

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
        assertEquals(
            DesktopVpnHandoverManager.MANUAL,
            desktopRouteConflictPrompt("warp", routeConflict.copy(handoverManager = null))?.handoverManager,
        )
        assertNull(desktopRouteConflictPrompt("warp", routeConflict.copy(errorCode = "OTHER")))
    }

    @Test
    fun `supported wire managers map to stable display labels and missing owners are omitted`() {
        val labels = mapOf(
            "network-manager" to "NetworkManager",
            "systemd-openvpn" to "systemd/OpenVPN",
            "systemd-wg-quick" to "systemd/wg-quick",
            "systemd-awg-quick" to "systemd/awg-quick",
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

        for (value in listOf(outcome, outcome.copy(handoverManager = "unsupported-manager"))) {
            val prompt = requireNotNull(desktopRouteConflictPrompt("warp", value))
            assertEquals(DesktopVpnHandoverManager.MANUAL, prompt.handoverManager)
            assertFalse(prompt.canAutomaticallyHandover)
            assertTrue(desktopRouteConflictInstructions(prompt).contains("повторите подключение"))
            assertTrue(desktopRouteConflictTitle(prompt).contains("tailscale0"))
        }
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

    @Test
    fun `confirmed packaged AmneziaWG quick manager permits explicit handover`() {
        val prompt = requireNotNull(
            desktopRouteConflictPrompt(
                "warp",
                DesktopEngineStartOutcome.Failed(
                    cleanupComplete = true,
                    message = "route conflict",
                    errorCode = "ROUTE_CONFLICT",
                    conflictInterface = "awg0",
                    conflictOwner = "amneziawg",
                    handoverManager = "systemd-awg-quick",
                ),
            ),
        )
        assertEquals(DesktopVpnHandoverManager.SYSTEMD_AWG_QUICK, prompt.handoverManager)
        assertTrue(desktopRouteConflictInstructions(prompt).contains("systemd/awg-quick"))
    }
}
