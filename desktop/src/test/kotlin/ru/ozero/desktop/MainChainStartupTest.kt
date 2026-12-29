package ru.ozero.desktop

import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import ru.ozero.desktop.engines.byedpi.ByeDpiDesktopCapabilities
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.settings.DesktopSplitTunnelMode
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome

internal class MainChainStartupTest : MainDesktopActionFixture() {
    override val capabilities = if (System.getProperty("os.name").startsWith("Linux", ignoreCase = true)) {
        ByeDpiDesktopCapabilities(true, true, true, "")
    } else {
        super.capabilities
    }

    @ParameterizedTest
    @EnumSource(DesktopSplitTunnelMode::class)
    fun `a valid subscription chain stops at the selected runtime when the architecture is unsupported`(
        splitMode: DesktopSplitTunnelMode,
    ) {
        val group = cachedSource("Chain")
        val servers = group.profiles.mapIndexed { index, server ->
            server.copy(
                profileJson = """
                    {"inbounds":[{"type":"socks","listen":"127.0.0.1","listen_port":10818}],
                     "outbounds":[{"type":"socks","tag":"proxy","server":"node$index.example","server_port":443},
                                  {"type":"direct","tag":"direct"}],
                     "route":{"final":"proxy"}}
                """.trimIndent(),
            )
        }
        with(desktop) {
            val linux = System.getProperty("os.name").startsWith("Linux", ignoreCase = true)
            if (linux) assertTrue(usesLinuxStandaloneByeDpiPolicy())
            if (linux && splitMode == DesktopSplitTunnelMode.BYPASS_LAN) {
                assertTrue(routingEditor.setPrivateDirect(true))
            }
            profile = SingboxDesktopProfile.parse(servers.first().profileJson)
            subscriptionGroups = listOf(group.copy(profiles = servers))
            userPreferences = userPreferences.copy(
                lastEngineId = "singbox",
                selectedServerId = "sb-${servers.first().id}",
                singboxSelectionId = "sb-${servers.first().id}",
                singboxChainProfileIds = servers.map { it.id },
                splitTunnelMode = splitMode,
                desktopProxyChainEnabled = false,
            )
            val previous = System.setProperty("os.arch", "aarch64")
            try {
                val windowsLanConflict = System.getProperty("os.name").startsWith("Windows", ignoreCase = true) &&
                    splitMode == DesktopSplitTunnelMode.BYPASS_LAN
                assertStartFailure(
                    "SINGBOX",
                    if (windowsLanConflict) {
                        LAN_BYPASS_CONFLICT
                    } else {
                        "The bundled sing-box runtime is available on x64 only."
                    },
                )
                userPreferences = userPreferences.copy(desktopProxyChainEnabled = true)
                assertStartFailure(
                    "SINGBOX", if (windowsLanConflict) LAN_BYPASS_CONFLICT else "Bundled ByeDPI supports x86_64 only",
                )
                val byeDpiFailure = when {
                    linux -> "Bundled ByeDPI supports x86_64 only"
                    splitMode == DesktopSplitTunnelMode.BYPASS_LAN ->
                        "Обход локальной сети несовместим с запретом прямого доступа к ней."
                    else -> "Offline ByeDPI"
                }
                assertStartFailure("BYEDPI", byeDpiFailure)
            } finally {
                if (previous == null) System.clearProperty("os.arch") else System.setProperty("os.arch", previous)
            }
            assertEquals(servers.first().id, selectedSubscriptionProfileId)
            assertEquals(servers.map { it.id }, userPreferences.singboxChainProfileIds)
        }
    }

    private fun assertStartFailure(engine: String, message: String) {
        val result = desktop.startDesktopEngine(engine).get(5, TimeUnit.SECONDS)
        assertEquals(DesktopEngineStartOutcome.Failed(true, message), result)
        assertNull(desktop.policyRuntime.currentPolicySession)
        assertNull(desktop.activeEngineId)
    }

    @Test
    fun `manual connect with a missing profile never starts automatic fallback`() {
        with(desktop) {
            userPreferences = userPreferences.copy(
                languageTag = "ru", manualEngineId = "SINGBOX", engineAutoPriority = listOf("WARP"),
            )
            val generation = desktopIpMetadataRequestGeneration.get()
            connectDesktopEngine()
            assertEquals("Импортируйте или выберите профиль Sing-box в его настройках.", profileError)
            userPreferences = userPreferences.copy(languageTag = "en")
            assertEquals("Import or select a profile in sing-box settings.", profileError)
            assertFalse(autoConnectPending)
            assertEquals(generation, desktopIpMetadataRequestGeneration.get())
            assertNull(activeEngineId)
            awaitUi {
                desktopLogStore.readRecent().any {
                    "connect_blocked reason=engine_not_configured engine=SINGBOX run=$desktopConnectionRunId" in it
                }
            }
        }
    }
}
