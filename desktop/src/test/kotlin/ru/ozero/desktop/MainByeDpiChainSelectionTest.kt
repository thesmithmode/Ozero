package ru.ozero.desktop

import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.byedpi.ByeDpiDesktopCapabilities
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.KaringHandover

internal class MainByeDpiAvailableChainSelectionTest : MainDesktopActionFixture() {
    override val capabilities = ByeDpiDesktopCapabilities(true, true, true, "")

    private fun requireLinux() {
        assumeTrue(System.getProperty("os.name").startsWith("Linux", ignoreCase = true))
    }

    @Test
    fun `sing-box selection composes the same subscription wrappers as sing-box`() {
        requireLinux()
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
            subscriptionGroups = listOf(group.copy(profiles = servers))
            profile = SingboxDesktopProfile.parse(servers.first().profileJson)
            userPreferences = userPreferences.copy(
                lastEngineId = "singbox",
                selectedServerId = "sb-${servers.first().id}",
                singboxSelectionId = "sb-${servers.first().id}",
                singboxChainProfileIds = listOf(servers.last().id),
                desktopProxyChainEnabled = true,
            )
            val composed = JSONObject(resolveConfiguredSingbox().getOrThrow().sourceJson)
            val outbounds = composed.getJSONArray("outbounds")
            assertEquals("ozero-chain-0", outbounds.getJSONObject(0).getString("tag"))
            assertEquals("node1.example", outbounds.getJSONObject(0).getString("server"))
            assertEquals("proxy", outbounds.getJSONObject(1).getString("tag"))
            assertEquals("ozero-chain-0", outbounds.getJSONObject(1).getString("detour"))
            assertNull(karingStartupSetupFailure("SINGBOX"))
        }
    }
}

internal class MainByeDpiChainSelectionTest : MainDesktopActionFixture() {
    private fun requireLinux() {
        assumeTrue(System.getProperty("os.name").startsWith("Linux", ignoreCase = true))
    }

    @Test
    fun `missing wrapper blocks direct startup and prevents taking over Karing`() = runBlocking {
        requireLinux()
        val group = cachedSource("Chain")
        val (selected, wrapper) = group.profiles
        val selectedJson = """
            {"inbounds":[{"type":"socks","listen":"127.0.0.1","listen_port":10818}],
             "outbounds":[{"type":"socks","tag":"proxy","server":"node.example","server_port":443}],
             "route":{"final":"proxy"}}
        """.trimIndent()
        val owner = DesktopVpnRouteOwner("tun0", "karing", 7)
        val commands = mutableListOf<Boolean>()
        with(desktop) {
            profile = SingboxDesktopProfile.parse(selectedJson)
            subscriptionGroups = listOf(group.copy(profiles = listOf(selected)))
            userPreferences = userPreferences.copy(
                lastEngineId = "singbox",
                selectedServerId = "sb-${selected.id}",
                singboxSelectionId = "sb-${selected.id}",
                singboxChainProfileIds = listOf(wrapper.id),
                desktopProxyChainEnabled = true,
            )
            val message = "Обновите подписку: один из узлов цепочки больше недоступен."
            assertEquals(message, karingStartupSetupFailure("SINGBOX"))
            assertEquals(
                DesktopEngineStartOutcome.Failed(true, message),
                startIdleDesktopEngine("SINGBOX", false, null).get(5, TimeUnit.SECONDS),
            )
            val handover = KaringHandover(
                linuxPreflight = { owner },
                snapshot = { setOf(owner) },
                send = {
                    commands += it
                    true
                },
                windows = { false },
                pause = { error("Unexpected disconnect wait") },
            )
            val result = handover.start(
                consent = true,
                systemVpn = true,
                validateBeforeHandover = { karingStartupSetupFailure("SINGBOX") },
            ) { error("Invalid chain must not start") }
            assertEquals(DesktopEngineStartOutcome.Failed(true, message), result)
            assertTrue(commands.isEmpty())
            assertNull(policyRuntime.currentPolicySession)
        }
    }

    @Test
    fun `manual ByeDPI stays independent of enabled sing-box chain on Linux`() {
        requireLinux()
        with(desktop) {
            userPreferences = userPreferences.copy(desktopProxyChainEnabled = true, manualEngineId = "BYEDPI")
            profile = null
            assertTrue(desktopPolicyEngineIdForAttempt("BYEDPI") != "byedpi-singbox")
            assertTrue(karingStartupSetupFailure("BYEDPI") != "Импортируйте профиль sing-box в настройках движка.")
            assertTrue(desktopRoutingSetupFailure("BYEDPI") != "Импортируйте профиль sing-box в настройках движка.")
        }
    }

    @Test
    fun `requested chain never falls back to standalone when the profile is absent or invalid`() {
        requireLinux()
        with(desktop) {
            userPreferences = userPreferences.copy(desktopProxyChainEnabled = true)
            profile = null
            val missing = "Импортируйте профиль sing-box в настройках движка."
            assertEquals(missing, karingStartupSetupFailure("SINGBOX"))
            assertEquals(
                DesktopEngineStartOutcome.Failed(true, missing),
                startIdleDesktopEngine("SINGBOX", false, null).get(5, TimeUnit.SECONDS),
            )
            profile = SingboxDesktopProfile.parse(
                """{"inbounds":[{"type":"socks","listen":"127.0.0.1","listen_port":10818}],
                   "outbounds":[{"type":"socks","tag":"proxy","server":"node.example","server_port":443}],
                   "route":{"final":"direct"}}""",
            )
            val invalid = "Не удалось собрать цепочку sing-box из выбранных профилей."
            assertEquals(invalid, karingStartupSetupFailure("SINGBOX"))
            assertEquals(
                DesktopEngineStartOutcome.Failed(true, invalid),
                startIdleDesktopEngine("SINGBOX", false, null).get(5, TimeUnit.SECONDS),
            )
        }
    }
}
