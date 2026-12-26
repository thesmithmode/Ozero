package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopRouteConflictPrompt
import ru.ozero.desktop.vpn.core.DesktopVpnHandoverManager
import ru.ozero.shared.routingui.RoutingGroupAction

internal class DesktopHandoverPromptValidationTest : MainDesktopActionFixture() {
    @Test
    @EnabledOnOs(OS.LINUX)
    fun `mixed native policy is checked again before a confirmed helper retry`() {
        val route = DesktopVpnRouteOwner("tun0", "Office", 7)
        val prompt = DesktopRouteConflictPrompt(
            engineId = "MASQUE",
            interfaceName = "tun0",
            ownerName = "Office",
            handoverManager = DesktopVpnHandoverManager.NETWORK_MANAGER,
            observedRoute = route,
            observedRouteCount = 1,
        )
        with(desktop) {
            assertTrue(canAutomaticallyHandover(prompt))
            assertTrue(routingEditor.setFinal(RoutingGroupAction.engine("fptn")))
            assertFalse(canAutomaticallyHandover(prompt))
            takeoverRouteSnapshot = { error("A changed policy must not inspect or disconnect the VPN") }
            val result = retryDesktopHandover(prompt).join()
            assertTrue(result is DesktopEngineStartOutcome.Failed && result.cleanupComplete)
            assertFalse(engineSwitch.cancelAttempt("MASQUE") == true)
            val direct = startIdleDesktopEngineAttempt(
                "MASQUE", true, null, null, route.copy(handoverManager = "network-manager"),
            ).join()
            assertTrue(direct is DesktopEngineStartOutcome.Failed && direct.cleanupComplete)
            assertFalse(policyRuntime.snapshot().operationPending)
            val karingPrompt = prompt.copy(ownerName = "karing", handoverManager = DesktopVpnHandoverManager.KARING)
            assertTrue(canAutomaticallyHandover(karingPrompt))
        }
    }

    @Test
    fun `malformed prompt cannot request a route snapshot or acquire a connection owner`() {
        val route = DesktopVpnRouteOwner("tun0", "karing", 7)
        val prompt = DesktopRouteConflictPrompt(
            engineId = "WARP",
            interfaceName = "tun0",
            ownerName = "karing",
            handoverManager = DesktopVpnHandoverManager.KARING,
            observedRoute = route,
        )
        desktop.takeoverRouteSnapshot = { error("Malformed prompt must not inspect routes") }
        for (invalid in listOf(
            prompt.copy(interfaceName = "tun1"),
            prompt.copy(observedRoute = route.copy(interfaceIndex = null)),
            prompt.copy(observedRoute = route.copy(interfaceIndex = 0)),
            prompt.copy(observedRoute = route.copy(interfaceIndex = -1)),
            prompt.copy(ownerName = "other"),
            prompt.copy(engineId = "OTHER"),
            prompt.copy(observedRoute = null),
        )) {
            val result = desktop.retryDesktopHandover(invalid).join()
            assertTrue(result is DesktopEngineStartOutcome.Failed && result.cleanupComplete)
            assertFalse(desktop.engineSwitch.cancelAttempt("WARP") == true)
        }
    }
}
