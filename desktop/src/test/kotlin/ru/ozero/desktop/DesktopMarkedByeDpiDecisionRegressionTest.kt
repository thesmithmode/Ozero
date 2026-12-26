package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.byedpi.ByeDpiDesktopCapabilities
import ru.ozero.desktop.settings.DesktopByeDpiHostsMode
import ru.ozero.desktop.settings.DesktopByeDpiSettings
import ru.ozero.desktop.settings.DesktopSplitTunnelMode
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.shared.routingui.DnsProvider
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroupAction
import java.util.concurrent.TimeUnit

internal class DesktopMarkedByeDpiDecisionRegressionTest : MainDesktopActionFixture() {
    override val capabilities =
        ByeDpiDesktopCapabilities(
            true,
            true,
            true,
            "Linux full tunnel",
        )

    @Test
    fun `default and Auto candidates select the same verifiable policy owner`() {
        assumeTrue(System.getProperty("os.name").startsWith("Linux", true))
        with(desktop) {
            userPreferences = userPreferences.copy(desktopProxyChainEnabled = false)
            byeDpiSettings = DesktopByeDpiSettings()
            assertTrue(usesLinuxStandaloneByeDpiPolicy())
            assertEquals("byedpi", desktopPolicyEngineIdForAttempt("BYEDPI"))
            assertNull(desktopRoutingSetupFailure("BYEDPI"))
            byeDpiSettings = DesktopByeDpiSettings(args = "--no-udp")
            assertFalse(usesLinuxStandaloneByeDpiPolicy())
            assertNull(desktopPolicyEngineIdForAttempt("BYEDPI"))
            assertNull(desktopRoutingSetupFailure("BYEDPI"))
        }
    }

    @Test
    fun `marked ByeDPI requires a DNS transport compatible with disabled UDP`() {
        val config =
            RoutingConfig(
                finalAction = RoutingGroupAction.Direct,
            )
        val message = "ByeDPI отключает UDP. Выберите защищённый DNS-over-HTTPS или разрешите UDP в параметрах ByeDPI."
        for (args in listOf("-U", "--no-udp")) {
            assertEquals(message, markedByeDpiPolicySetupFailure(config, false, args))
            assertNull(
                markedByeDpiPolicySetupFailure(
                    config.copy(dnsProvider = DnsProvider.CLOUDFLARE),
                    false,
                    args,
                ),
            )
        }
        assertNull(markedByeDpiPolicySetupFailure(config, false, "-o1"))
        assertEquals("Параметры ByeDPI некорректны.", markedByeDpiPolicySetupFailure(config, false, "--daemon"))
    }

    @Test
    fun `marked Linux preflight fails before allocation when no UDP conflicts with engine DNS`() {
        assumeTrue(System.getProperty("os.name").startsWith("Linux", true))
        with(desktop) {
            assertTrue(routingEditor.setFinal(RoutingGroupAction.Direct))
            assertTrue(routingEditor.setPrivateDirect(true))
            userPreferences =
                userPreferences.copy(
                    desktopProxyChainEnabled = false,
                    splitTunnelMode = DesktopSplitTunnelMode.BYPASS_LAN,
                )
            byeDpiSettings = DesktopByeDpiSettings(args = "--no-udp")
            assertTrue(usesLinuxStandaloneByeDpiPolicy())
            val message = "ByeDPI отключает UDP. Выберите защищённый DNS-over-HTTPS " +
                "или разрешите UDP в параметрах ByeDPI."
            assertEquals(message, desktopRoutingSetupFailure("BYEDPI"))
            assertEquals(
                DesktopEngineStartOutcome.Failed(true, message),
                startIdleDesktopEngine("BYEDPI", false, null).get(5, TimeUnit.SECONDS),
            )
            assertNull(policyRuntime.currentPolicySession)
            assertNull(activeEngineId)
        }
    }

    @Test
    fun `handover checks actual ByeDPI host configuration before releasing competing VPN`() {
        with(desktop) {
            assertNull(karingStartupSetupFailure("BYEDPI"))
            byeDpiSettings =
                DesktopByeDpiSettings(
                    hostsMode = DesktopByeDpiHostsMode.WHITELIST,
                )
            assertEquals("Параметры ByeDPI некорректны.", karingStartupSetupFailure("BYEDPI"))
            assertNull(policyRuntime.currentPolicySession)
            assertNull(activeEngineId)
        }
    }
}
