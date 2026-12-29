package ru.ozero.desktop

import java.nio.file.Files
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntimeTestTarget
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.settings.DesktopByeDpiHostsMode
import ru.ozero.desktop.settings.DesktopByeDpiSettings
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopSplitTunnelMode
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopProxyEngine
import ru.ozero.shared.routingui.RoutingGroupAction

internal class MainTargetPolicyActionsTest : MainDesktopActionFixture() {
    private val unmanaged = object : DesktopProxyEngine {
        override val id = "singbox"
        override fun start(configJson: String): Nothing = error("Unexpected proxy startup")
    }

    private fun unmanagedOutcome() = desktop.connectPolicyProxyEngine(
        unmanaged, POLICY_TEST_SINGBOX_PROFILE, listOf("192.0.2.7"), false, unmanaged.id, ipv6Enabled = true,
    ).get(5, TimeUnit.SECONDS)

    @Test
    fun `invalid routing rejects an unmanaged proxy without assuming close support`() {
        val path = DesktopPaths.current.routingPolicy()
        Files.createDirectories(path.parent)
        Files.writeString(path, "{broken")
        assertFalse(desktop.routingEditor.valid)
        val message = "Исправьте ошибки правил маршрутизации перед подключением."
        assertEquals(DesktopEngineStartOutcome.Failed(true, message), unmanagedOutcome())
        assertNull(desktop.policyRuntime.currentPolicySession)
    }

    @Test
    fun `unavailable targets release prepared engines and retain failed cleanup for retry`() {
        with(desktop) {
            assertTrue(routingEditor.setFinal(RoutingGroupAction.engine("warp")))
            val missing = unmanagedOutcome() as DesktopEngineStartOutcome.Failed
            assertTrue(missing.message.contains("unavailable live targets: warp"))
            assertTrue(missing.cleanupComplete)
            val events = mutableListOf<String>()
            val first = DesktopPolicyRuntimeTestTarget("fptn", 25001, events, failFirstClose = true)
            val second = DesktopPolicyRuntimeTestTarget("opera", 25002, events)
            val failed = startPolicyTargets(listOf(first, second), false).get(5, TimeUnit.SECONDS)
            assertEquals(missing.copy(cleanupComplete = false), failed)
            assertEquals(listOf("target:opera", "target:fptn"), events)
            first.close()
            assertEquals(2, first.closeCount.get())
            assertNull(policyRuntime.currentPolicySession)
        }
    }

    @Test
    fun `closed runtime rejects an unmanaged engine and unknown proxy IDs fail before launch`() {
        with(desktop) {
            assertTrue(policyRuntime.stopAndClose())
            assertEquals(DesktopEngineStartOutcome.Rejected, unmanagedOutcome())
            val result = connectProxyEngine("unknown", "{}", emptyList(), false).get(5, TimeUnit.SECONDS)
            assertTrue(result is DesktopEngineStartOutcome.Failed)
            assertTrue((result as DesktopEngineStartOutcome.Failed).cleanupComplete)
            assertNull(policyRuntime.currentPolicySession)
        }
    }

    @Test
    fun `a secondary sing-box target cannot silently skip a missing subscription hop`() {
        val group = cachedSource("Servers")
        val (primary, missing) = group.profiles
        with(desktop) {
            profile = SingboxDesktopProfile.parse(primary.profileJson)
            subscriptionGroups = listOf(group.copy(profiles = listOf(primary), serverCount = 1))
            userPreferences = userPreferences.copy(
                lastEngineId = "singbox",
                selectedServerId = "sb-${primary.id}",
                singboxSelectionId = "sb-${primary.id}",
                singboxChainProfileIds = listOf(missing.id),
            )
            val reason = assertThrows(IllegalStateException::class.java) {
                configuredProxyTargetFactories(setOf("warp", "singbox"), setOf("warp"), true)
            }
            assertEquals(resolveConfiguredSingbox().exceptionOrNull()?.message, reason.message)
            assertTrue(reason.message.orEmpty().contains("узлов цепочки"))
            assertTrue(configuredProxyTargetFactories(setOf("warp"), setOf("warp"), true).isEmpty())
            assertNull(policyRuntime.currentPolicySession)
        }
    }

    @Test
    fun `a targetless start cannot launch a classifier or consume a configured engine`() {
        saveLocalMasqueProfile()
        with(desktop) {
            profile = SingboxDesktopProfile.parse(cachedSource("Local").profiles.first().profileJson)
            userPreferences = userPreferences.copy(operaServerAddress = "node.example,192.0.2.1:443")
            val prepared = setOf("masque", "opera")
            val targets = configuredProxyTargetFactories(prepared + "singbox", prepared, true)
            assertEquals(listOf("singbox"), targets.map { it.engineId })
            assertTrue("masque" in configuredProxyEngineIds())
            val result = startPolicyTargets(emptyList(), false).get(5, TimeUnit.SECONDS)
            assertTrue(result is DesktopEngineStartOutcome.Failed)
            assertTrue((result as DesktopEngineStartOutcome.Failed).cleanupComplete)
            assertNull(policyRuntime.currentPolicySession)
        }
    }

    @ParameterizedTest
    @EnumSource(DesktopSplitTunnelMode::class)
    fun `an unwrapped sing-box profile validates chain settings and targets before extraction`(
        mode: DesktopSplitTunnelMode,
    ) {
        with(desktop) {
            if (mode == DesktopSplitTunnelMode.BYPASS_LAN &&
                System.getProperty("os.name").startsWith("Linux", ignoreCase = true)
            ) {
                assertTrue(routingEditor.setPrivateDirect(true))
            }
            profile = SingboxDesktopProfile.parse(
                """
                {"inbounds":[{"type":"socks","listen":"127.0.0.1","listen_port":10818}],
                 "outbounds":[{"type":"socks","tag":"proxy","server":"node.example","server_port":443}],
                 "route":{"final":"proxy"}}
                """.trimIndent(),
            )
            userPreferences = userPreferences.copy(
                splitTunnelMode = mode,
                desktopProxyChainEnabled = true,
                singboxChainProfileIds = listOf("stale"),
            )
            assertNull(selectedSubscriptionProfileId)
            assertTrue(routingEditor.setFinal(RoutingGroupAction.engine("warp")))
            byeDpiSettings = DesktopByeDpiSettings(hostsMode = DesktopByeDpiHostsMode.WHITELIST)
            val windowsFailure = windowsWarpPolicyFailure(mode)
            assertEquals(windowsFailure ?: "Параметры ByeDPI некорректны.", setupFailure("SINGBOX"))
            byeDpiSettings = DesktopByeDpiSettings()
            val missing = setupFailure("SINGBOX")
            if (windowsFailure != null) {
                assertEquals(windowsFailure, missing)
                userPreferences = userPreferences.copy(splitTunnelMode = DesktopSplitTunnelMode.ALL)
            } else {
                assertTrue(missing.contains("unavailable live targets: warp"))
            }
            assertTrue(routingEditor.setFinal(RoutingGroupAction.engine("singbox")))
            assertTrue(setupFailure("SINGBOX").contains("share a fixed local SOCKS port"))
        }
    }

    @ParameterizedTest
    @EnumSource(DesktopSplitTunnelMode::class)
    fun `configured proxy engines honor unavailable routing targets before session startup`(
        mode: DesktopSplitTunnelMode,
    ) {
        saveLocalMasqueProfile()
        with(desktop) {
            if (mode == DesktopSplitTunnelMode.BYPASS_LAN &&
                System.getProperty("os.name").startsWith("Linux", ignoreCase = true)
            ) {
                assertTrue(routingEditor.setPrivateDirect(true))
            }
            assertTrue(routingEditor.setFinal(RoutingGroupAction.engine("warp")))
            userPreferences = userPreferences.copy(
                operaServerAddress = "node.example,192.0.2.1:443",
                splitTunnelMode = mode,
            )
            for (id in listOf("OPERA", "MASQUE")) {
                val reason = setupFailure(id)
                val windowsFailure = windowsWarpPolicyFailure(mode)
                if (windowsFailure != null) {
                    assertEquals(windowsFailure, reason, id)
                } else {
                    assertTrue(
                        reason.contains("unavailable live targets: warp") ||
                            reason == "A required desktop proxy runtime is missing from the package." ||
                            reason == "Desktop proxy runtimes are available on x64 only." ||
                            reason == "Desktop proxy runtimes support Windows and Linux only.",
                        "$id: $reason",
                    )
                }
            }
        }
    }

    private fun windowsWarpPolicyFailure(mode: DesktopSplitTunnelMode): String? {
        if (!System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) return null
        return if (mode == DesktopSplitTunnelMode.BYPASS_LAN) {
            LAN_BYPASS_CONFLICT
        } else {
            "Windows не поддерживает WARP внутри пользовательских правил маршрутизации. " +
                "Уберите WARP из правил или выберите отдельный полный туннель WARP."
        }
    }

    private fun setupFailure(id: String): String {
        val result = desktop.startIdleDesktopEngine(id, false, null).get(5, TimeUnit.SECONDS)
        assertTrue(result is DesktopEngineStartOutcome.Failed, id)
        assertTrue((result as DesktopEngineStartOutcome.Failed).cleanupComplete)
        assertNull(desktop.policyRuntime.currentPolicySession)
        return result.message
    }
}
