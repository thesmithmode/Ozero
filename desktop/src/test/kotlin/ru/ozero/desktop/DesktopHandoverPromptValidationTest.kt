package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopRouteConflictPrompt
import ru.ozero.desktop.vpn.core.DesktopVpnHandoverManager

internal class DesktopHandoverPromptValidationTest : MainDesktopActionFixture() {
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
            prompt.copy(observedRoute = null),
        )) {
            val result = desktop.retryDesktopHandover(invalid).join()
            assertTrue(result is DesktopEngineStartOutcome.Failed && result.cleanupComplete)
            assertFalse(desktop.engineSwitch.cancelAttempt("WARP") == true)
        }
    }
}
