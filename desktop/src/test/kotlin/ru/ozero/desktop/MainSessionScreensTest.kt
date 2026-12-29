package ru.ozero.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.settings.DESKTOP_GFVPN_SETTINGS_SCROLL_TEST_TAG
import ru.ozero.desktop.vpn.core.DesktopVpnController.State

@OptIn(ExperimentalTestApi::class)
internal class MainSessionScreensTest : MainAppContentFixture() {
    @ParameterizedTest
    @ValueSource(strings = ["ACTIVE_UNVERIFIED", "VERIFIED"])
    fun `traffic history excludes active sessions while home distinguishes proxy and WARP`(status: String) {
        content(SettingsDestination.TrafficStats) { state ->
            val stage = State.valueOf(status)
            val proxy = state.proxyConnectionSnapshot
            val fptn = state.fptnSnapshot
            val warp = state.warpConnectionSnapshot
            val singbox = state.connectionSnapshot
            fun show(label: String, change: DesktopAppState.() -> Unit) {
                runOnIdle { state.change() }
                settle()
                onNodeWithText("0 сессий").assertExists()
                onNodeWithText("Сеанс $label активен", substring = true).assertDoesNotExist()
                if (label != "SINGBOX") {
                    runOnIdle { assertEquals(label, state.homeOtherSession().label?.uppercase()) }
                }
            }
            show("FPTN") { fptnSnapshot = fptn.copy(state = stage) }
            show("BYEDPI") {
                fptnSnapshot = fptn
                byeDpiState = stage
            }
            show("PROXY") {
                byeDpiState = State.STOPPED
                proxyConnectionSnapshot = proxy.copy(state = stage, engineId = null)
            }
            show("OPERA") { proxyConnectionSnapshot = proxy.copy(state = stage, engineId = "opera") }
            runOnIdle {
                state.warpConnectionSnapshot = warp.copy(
                    state = DesktopWarpConnection.State.valueOf(status), sessionPresent = true,
                )
            }
            settle()
            onNodeWithText("Сеанс OPERA активен", substring = true).assertDoesNotExist()
            runOnIdle { assertEquals("WARP", state.homeOtherSession().label) }
            onNodeWithText("Текущий WARP-сеанс подключён", substring = true).assertDoesNotExist()
            show("SINGBOX") { connectionSnapshot = singbox.copy(state = stage) }
            runOnIdle {
                state.connectionSnapshot = singbox
                state.proxyConnectionSnapshot = proxy
                state.warpConnectionSnapshot = warp
                state.fptnSnapshot = fptn
                state.byeDpiState = State.STOPPED
            }
            settle()
            onNodeWithText("Сеанс SINGBOX активен", substring = true).assertDoesNotExist()
            onNodeWithText("Текущий WARP-сеанс подключён", substring = true).assertDoesNotExist()
        }
    }

    @Test
    fun `GFVPN prefers local errors and ignores failures from unrelated sessions`() {
        val privatePath = fixturePosixPath()
        content(SettingsDestination.GfVpn, configure = {
            userPreferences = userPreferences.copy(languageTag = "ru")
            proxyConnectionSnapshot = proxyConnectionSnapshot.copy(
                engineId = "opera",
                state = State.FAILED,
                errorMessage = "Proxy failure $privatePath/secret",
            )
        }) { state ->
            click(onNodeWithContentDescription("Дополнительные настройки gfVPN"))
            onNodeWithText("Не удалось подключить gfVPN.").assertDoesNotExist()
            runOnIdle { state.proxyConnectionSnapshot = state.proxyConnectionSnapshot.copy(engineId = "gfvpn") }
            settle()
            scrollLazy("messages", DESKTOP_GFVPN_SETTINGS_SCROLL_TEST_TAG)
            onNodeWithText("Не удалось подключить gfVPN.").assertExists()
            onNodeWithText(privatePath, substring = true).assertDoesNotExist()
            runOnIdle {
                state.gfVpnErrorMessage.setResource("desktop_engine_gfvpn_save")
                state.gfVpnStatusMessage.setResource("desktop_engine_gfvpn_measuring")
            }
            settle()
            scrollLazy("messages", DESKTOP_GFVPN_SETTINGS_SCROLL_TEST_TAG)
            onNodeWithText("Не удалось подключить gfVPN.").assertDoesNotExist()
            onNodeWithText("Не удалось сохранить настройки gfVPN.").assertExists()
            onNodeWithText("Проверка задержки…").assertExists()
        }
    }

    @Test
    fun `ByeDPI settings do not duplicate session controls or errors`() {
        content(SettingsDestination.ByeDpi, configure = { byeDpiFailure = "Standalone failure" }) { state ->
            val idle = state.proxyConnectionSnapshot
            onNodeWithText("Standalone failure").assertDoesNotExist()
            onNodeWithText("Подключить ByeDPI").assertDoesNotExist()
            runOnIdle {
                state.proxyConnectionSnapshot = idle.copy(
                    state = State.FAILED,
                    engineId = "byedpi-singbox",
                    errorMessage = "Chained failure",
                )
            }
            settle()
            onNodeWithText("Chained failure").assertDoesNotExist()
            onNodeWithText("Отключить ByeDPI").assertDoesNotExist()
        }
    }

    @Test
    fun `MASQUE registration stays disabled until other proxy activity ends`() {
        content(SettingsDestination.Masque) { state ->
            val idle = state.proxyConnectionSnapshot
            click(onNodeWithTag("warp_transport_masque"))
            val register = onNodeWithText("Зарегистрировать WARP")
            register.assertIsEnabled()
            click(register)
            onNodeWithText("Условия Cloudflare").assertExists()
            click("Отмена")
            onNodeWithText("Условия Cloudflare").assertDoesNotExist()
            runOnIdle { state.proxyConnectionSnapshot = idle.copy(operationPending = true) }
            settle()
            register.assertIsNotEnabled()
            runOnIdle { state.proxyConnectionSnapshot = idle.copy(state = State.VERIFIED) }
            settle()
            register.assertIsNotEnabled()
            runOnIdle { state.proxyConnectionSnapshot = idle }
            settle()
            register.assertIsEnabled()
        }
    }

    @Test
    fun `sing-box import waits for the other engine to finish`() {
        var selections = 0
        content(SettingsDestination.Singbox, configure = {
            ui = ui.copy(chooseSingboxProfileFile = {
                selections++
                null
            })
        }) { state ->
            click(onNodeWithTag("singbox_add_button"))
            val importButton = onNodeWithText("Импортировать JSON-профиль")
            val warp = state.warpConnectionSnapshot
            val fptn = state.fptnSnapshot
            val transitions = listOf<DesktopAppState.() -> Unit>(
                { warpConnectionSnapshot = warp.copy(sessionPresent = true) },
                { byeDpiOperationPending = true },
                { byeDpiState = State.ACTIVE_UNVERIFIED },
                { fptnSnapshot = fptn.copy(operationPending = true) },
                { fptnSnapshot = fptn.copy(state = State.VERIFIED) },
            )
            for (transition in transitions) {
                importButton.assertIsEnabled()
                runOnIdle { state.transition() }
                settle()
                importButton.assertIsNotEnabled()
                runOnIdle {
                    state.warpConnectionSnapshot = warp
                    state.byeDpiOperationPending = false
                    state.byeDpiState = State.STOPPED
                    state.fptnSnapshot = fptn
                }
                settle()
            }
            importButton.assertIsEnabled()
            click(importButton)
            assertEquals(1, selections)
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["singbox", "warp", "proxy", "byedpi", "fptn"])
    fun `restore checks pending operations before opening any file dialog`(owner: String) {
        content(SettingsDestination.Backup, configure = {
            backupDialogLauncher = object : DesktopBackupDialogLauncher {
                override fun chooseBackupFile(save: Boolean): Nothing = error("Unexpected file dialog")
                override fun requestPassword(confirm: Boolean): Nothing = error("Unexpected password dialog")
            }
            when (owner) {
                "singbox" -> connectionSnapshot = connectionSnapshot.copy(operationPending = true)
                "warp" -> warpConnectionSnapshot = warpConnectionSnapshot.copy(operationPending = true)
                "proxy" -> proxyConnectionSnapshot = proxyConnectionSnapshot.copy(operationPending = true)
                "byedpi" -> byeDpiOperationPending = true
                "fptn" -> fptnSnapshot = fptnSnapshot.copy(operationPending = true)
                else -> error("Unknown owner $owner")
            }
        }) { state ->
            click("Импортировать настройки")
            awaitMessage("Перед восстановлением завершите все операции VPN и подписок.")
            assertFalse(state.desktopBackupBusy)
            assertNull(state.policyRuntime.currentPolicySession)
        }
    }
}
