package ru.ozero.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithText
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
    fun `traffic follows the live session and distinguishes an unnamed proxy from WARP`(status: String) {
        content(SettingsDestination.TrafficStats) { state ->
            val stage = State.valueOf(status)
            val proxy = state.proxyConnectionSnapshot
            val fptn = state.fptnSnapshot
            val warp = state.warpConnectionSnapshot
            val singbox = state.connectionSnapshot
            fun show(label: String, change: DesktopAppState.() -> Unit) {
                runOnIdle { state.change() }
                settle()
                onNodeWithText("Сеанс $label активен", substring = true).assertExists()
            }
            show("FPTN") { fptnSnapshot = fptn.copy(state = stage) }
            show("BYEDPI") { byeDpiState = stage }
            show("PROXY") { proxyConnectionSnapshot = proxy.copy(state = stage, engineId = null) }
            show("OPERA") { proxyConnectionSnapshot = proxy.copy(state = stage, engineId = "opera") }
            runOnIdle {
                state.warpConnectionSnapshot = warp.copy(state = DesktopWarpConnection.State.valueOf(status))
            }
            settle()
            onNodeWithText("Сеанс OPERA активен", substring = true).assertDoesNotExist()
            onNodeWithText("Текущий WARP-сеанс подключён", substring = true).assertExists()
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
        content(SettingsDestination.GfVpn, configure = {
            proxyConnectionSnapshot = proxyConnectionSnapshot.copy(
                engineId = "opera",
                state = State.FAILED,
                errorMessage = "Proxy failure",
            )
        }) { state ->
            onNodeWithText("Proxy failure").assertDoesNotExist()
            runOnIdle { state.proxyConnectionSnapshot = state.proxyConnectionSnapshot.copy(engineId = "gfvpn") }
            settle()
            scrollLazy("messages", DESKTOP_GFVPN_SETTINGS_SCROLL_TEST_TAG)
            onNodeWithText("Proxy failure").assertExists()
            runOnIdle {
                state.gfVpnError = "Settings failure"
                state.gfVpnMessage = "Local notice"
            }
            settle()
            scrollLazy("messages", DESKTOP_GFVPN_SETTINGS_SCROLL_TEST_TAG)
            onNodeWithText("Proxy failure").assertDoesNotExist()
            onNodeWithText("Settings failure").assertExists()
            onNodeWithText("Local notice").assertExists()
        }
    }

    @Test
    fun `standalone and chained ByeDPI settings report only the owning session failure`() {
        content(SettingsDestination.ByeDpi, configure = { byeDpiFailure = "Standalone failure" }) { state ->
            val idle = state.proxyConnectionSnapshot
            onNodeWithText("Standalone failure").assertExists()
            runOnIdle { state.byeDpiOperationPending = true }
            settle()
            onNodeWithText("Подготовка…").assertIsNotEnabled()
            runOnIdle {
                state.byeDpiOperationPending = false
                state.proxyConnectionSnapshot = idle.copy(operationPending = true, engineId = "opera")
            }
            settle()
            onNodeWithText("Подготовка…").assertIsNotEnabled()
            runOnIdle {
                state.proxyConnectionSnapshot = idle.copy(
                    state = State.FAILED,
                    engineId = "byedpi-singbox",
                    errorMessage = "Chained failure",
                )
            }
            settle()
            onNodeWithText("Standalone failure").assertDoesNotExist()
            onNodeWithText("Chained failure").assertExists()
            onNodeWithText("Отключить ByeDPI").assertIsEnabled()
        }
    }

    @Test
    fun `MASQUE registration stays disabled until other proxy activity ends`() {
        content(SettingsDestination.Masque) { state ->
            val idle = state.proxyConnectionSnapshot
            val register = onNodeWithText("Зарегистрировать WARP")
            register.assertIsEnabled()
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
        content(SettingsDestination.Singbox) { state ->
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
            confirmBackupImport()
            awaitMessage("Перед восстановлением завершите все операции VPN и подписок.")
            assertFalse(state.desktopBackupBusy)
            assertNull(state.policyRuntime.currentPolicySession)
        }
    }
}
