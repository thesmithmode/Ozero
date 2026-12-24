package ru.ozero.desktop

import java.util.concurrent.TimeUnit
import javax.swing.SwingUtilities
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopStrings
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.shared.routingui.RoutingGroupAction

internal class MainTelegramSecondaryGateTest : MainDesktopActionFixture() {
    @Test
    fun `a portable TGWSS route is refused before preparing the primary engine`() {
        with(desktop) {
            SwingUtilities.invokeAndWait {
                assertTrue(routingEditor.setFinal(RoutingGroupAction.engine("tgwss")))
                assertFalse("tgwss" in configuredProxyEngineIds())
                val expected = DesktopStrings.get(
                    "desktop_tg_unavailable", DesktopStrings.resolveTag(userPreferences.languageTag),
                )
                for ((manual, policyId) in listOf(
                    "WARP" to "warp", "FPTN" to "fptn", "SINGBOX" to "singbox",
                    "GFVPN" to "gfvpn"
                )) {
                    assertEquals(expected, karingPolicySetupFailure(policyId))
                    assertEquals(expected, desktopRoutingSetupFailure(manual))
                    val result = startIdleDesktopEngineAttempt(manual, false, null, null).get(5, TimeUnit.SECONDS)
                    assertTrue(result is DesktopEngineStartOutcome.Failed)
                    result as DesktopEngineStartOutcome.Failed
                    assertTrue(result.cleanupComplete)
                    assertEquals(expected, result.message)
                    assertTrue(policyRuntime.snapshot().reservedEngineIds.isEmpty())
                    assertFalse(warpConnection.snapshot().sessionPresent)
                }
            }
        }
    }
}
