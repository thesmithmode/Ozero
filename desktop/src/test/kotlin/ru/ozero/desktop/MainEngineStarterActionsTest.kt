package ru.ozero.desktop

import java.nio.file.Files
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Runtime
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Settings
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.settings.DESKTOP_TGWSS_BLOCKER_UI
import ru.ozero.desktop.settings.DesktopByeDpiHostsMode
import ru.ozero.desktop.settings.DesktopByeDpiSettings
import ru.ozero.desktop.settings.DesktopEngineOption
import ru.ozero.desktop.settings.DesktopGfVpnController
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopSplitTunnelMode
import ru.ozero.desktop.settings.DesktopStrings
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopVpnController.State
import ru.ozero.shared.routingui.RoutingGroupAction

internal class MainEngineStarterActionsTest : MainDesktopActionFixture() {
    private fun failure(id: String): String {
        val result = desktop.startIdleDesktopEngine(id, false, null).get(5, TimeUnit.SECONDS)
        assertTrue(result is DesktopEngineStartOutcome.Failed, id)
        assertTrue((result as DesktopEngineStartOutcome.Failed).cleanupComplete, id)
        assertNull(desktop.policyRuntime.currentPolicySession)
        return result.message
    }

    @ParameterizedTest
    @EnumSource(value = DesktopEngineOption::class, mode = EnumSource.Mode.EXCLUDE, names = ["OPERA"])
    fun `missing credentials and unsupported engines stop before creating any session`(engine: DesktopEngineOption) {
        desktop.userPreferences = desktop.userPreferences.copy(languageTag = "ru")
        val expected = when (engine) {
            DesktopEngineOption.URNETWORK -> "Подтвердите условия URnetwork перед Auto-подключением."
            DesktopEngineOption.WARP -> "Импортируйте профиль WARP перед подключением."
            DesktopEngineOption.SINGBOX -> "Импортируйте профиль sing-box в настройках движка."
            DesktopEngineOption.FPTN -> "Импортируйте токен и выберите сервер FPTN перед подключением."
            DesktopEngineOption.OPERA -> error("Automatic Opera is configured by default")
            DesktopEngineOption.MASQUE -> "Зарегистрируйте MASQUE-профиль перед подключением."
            DesktopEngineOption.BYEDPI -> "Offline ByeDPI"
            DesktopEngineOption.TGWSS -> DESKTOP_TGWSS_BLOCKER_UI
            DesktopEngineOption.GFVPN -> if (desktop.gfVpnController.supported) {
                DesktopGfVpnController.MISSING_NODES_MESSAGE
            } else {
                GfVpnV2Runtime.UNSUPPORTED_MESSAGE
            }
        }
        assertEquals(expected, failure(engine.name))
        assertNull(desktop.activeEngineId)
    }

    @ParameterizedTest
    @ValueSource(strings = ["en", "fr", "ja"])
    fun `unsupported TGWSS explains its gate in the selected language without starting a session`(language: String) {
        desktop.userPreferences = desktop.userPreferences.copy(languageTag = language)
        val expected = DesktopStrings.get("desktop_tg_unavailable", language)
        assertNotEquals(DESKTOP_TGWSS_BLOCKER_UI, expected)
        assertEquals(expected, failure(DesktopEngineOption.TGWSS.name))
        assertNull(desktop.activeEngineId)
    }

    @Test
    fun `a loaded FPTN token still needs a server belonging to it`() {
        saveLocalFptnToken()
        with(desktop) {
            val server = checkNotNull(fptnToken).servers.single()
            selectedFptnServer = null
            selectFptnServer(server.copy(host = "other.example"))
            assertNull(selectedFptnServer)
            assertFalse(desktopEngineReadiness.fptnConfigured)
            assertEquals("Импортируйте токен и выберите сервер FPTN перед подключением.", failure("FPTN"))
            fptnToken = null
            selectFptnServer(server)
            assertNull(selectedFptnServer)
            assertNull(userPreferences.fptnServerId)
        }
    }

    @Test
    fun `corrupt rules prevent direct and coordinated startup without enabling standalone ByeDPI`() {
        val file = DesktopPaths.current.routingPolicy()
        Files.createDirectories(file.parent)
        Files.writeString(file, "{broken")
        assertFalse(desktop.routingEditor.valid)
        val message = "Исправьте ошибки правил маршрутизации перед подключением."
        assertEquals(message, failure("FPTN"))
        assertEquals(
            DesktopEngineStartOutcome.Failed(true, message),
            desktop.startDesktopEngine("FPTN").get(5, TimeUnit.SECONDS),
        )
        assertEquals(message, failure("BYEDPI"))
        assertEquals("{broken", Files.readString(file))
    }

    @Test
    fun `a malformed subscription wrapper cannot become an unwrapped connection`() {
        val group = cachedSource("Chain")
        val selected = group.profiles.first()
        val invalid = group.profiles.last().copy(profileJson = "{}")
        with(desktop) {
            subscriptionGroups = listOf(group.copy(profiles = listOf(selected, invalid)))
            userPreferences = userPreferences.copy(
                lastEngineId = "singbox",
                selectedServerId = "sb-${selected.id}",
                singboxChainProfileIds = listOf(invalid.id),
            )
            profile = SingboxDesktopProfile.parse(selected.profileJson)
            assertEquals("Не удалось собрать цепочку sing-box из выбранных профилей.", failure("SINGBOX"))
            assertEquals(listOf(invalid.id), userPreferences.singboxChainProfileIds)
        }
    }

    @ParameterizedTest
    @EnumSource(DesktopSplitTunnelMode::class)
    fun `missing policy target stops prepared engines before launch`(mode: DesktopSplitTunnelMode) {
        with(desktop) {
            if (mode == DesktopSplitTunnelMode.BYPASS_LAN &&
                System.getProperty("os.name").startsWith("Linux", ignoreCase = true)
            ) {
                assertTrue(routingEditor.setPrivateDirect(true))
            }
            assertTrue(routingEditor.setFinal(RoutingGroupAction.engine("warp")))
            userPreferences = userPreferences.copy(splitTunnelMode = mode)
            val windowsLanConflict = System.getProperty("os.name").startsWith("Windows", ignoreCase = true) &&
                mode == DesktopSplitTunnelMode.BYPASS_LAN
            assertEquals(
                if (windowsLanConflict) LAN_BYPASS_CONFLICT else
                    "Полный туннель ByeDPI требует DNS движка и изменения правил. " +
                        "Чтобы сохранить правила, включите цепочку с профилем sing-box.",
                failure("BYEDPI"),
            )
            if (gfVpnController.supported) {
                gfVpnSettings = GfVpnV2Settings(manualLinks = "trojan://pw@192.0.2.1:443#Manual")
                val reason = failure("GFVPN")
                if (System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) {
                    val expected = if (windowsLanConflict) LAN_BYPASS_CONFLICT else
                        "Windows не поддерживает WARP внутри пользовательских правил маршрутизации. " +
                            "Уберите WARP из правил или выберите отдельный полный туннель WARP."
                    assertEquals(expected, reason)
                } else {
                    assertTrue(reason.contains("unavailable live targets: warp"))
                }
            }
            val chainProfile = org.json.JSONObject(cachedSource("Chain").profiles.first().profileJson)
            chainProfile.getJSONArray("outbounds").getJSONObject(0).put("tag", "proxy")
            chainProfile.put("route", org.json.JSONObject().put("final", "proxy"))
            profile = SingboxDesktopProfile.parse(chainProfile.toString())
            userPreferences = userPreferences.copy(desktopProxyChainEnabled = true)
            if (System.getProperty("os.name").startsWith("Linux", ignoreCase = true)) {
                assertEquals(
                    "Routing policy references unavailable live targets: warp. " +
                        "Configure the referenced engine before connecting.",
                    failure("BYEDPI"),
                )
                byeDpiSettings = DesktopByeDpiSettings(hostsMode = DesktopByeDpiHostsMode.WHITELIST)
                assertEquals("Параметры ByeDPI некорректны.", failure("BYEDPI"))
            }
        }
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `Windows rejects WARP as a custom policy target before starting a supported engine`() {
        with(desktop) {
            assertTrue(routingEditor.setFinal(RoutingGroupAction.engine("warp")))
            assertEquals(
                "Windows не поддерживает WARP внутри пользовательских правил маршрутизации. " +
                    "Уберите WARP из правил или выберите отдельный полный туннель WARP.",
                failure("SINGBOX"),
            )
            assertFalse(warpConnection.snapshot().sessionPresent)
            assertTrue(policyRuntime.snapshot().reservedEngineIds.isEmpty())
        }
    }

    @Test
    fun `active engine follows the session owner and normalizes chained ByeDPI`() {
        with(desktop) {
            byeDpiState = State.STARTING
            assertEquals("BYEDPI", activeEngineId)
            connectionSnapshot = connectionSnapshot.copy(state = State.VERIFIED)
            assertEquals("SINGBOX", activeEngineId)
            proxyConnectionSnapshot = proxyConnectionSnapshot.copy(state = State.VERIFIED, engineId = null)
            assertNull(activeEngineId)
            proxyConnectionSnapshot = proxyConnectionSnapshot.copy(engineId = "byedpi-singbox")
            assertEquals("BYEDPI", activeEngineId)
        }
    }
}
