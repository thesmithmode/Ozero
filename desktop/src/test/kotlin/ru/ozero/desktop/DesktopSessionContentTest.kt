package ru.ozero.desktop

import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runComposeUiTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopConnection
import ru.ozero.desktop.settings.DesktopByeDpiSettings
import ru.ozero.desktop.settings.DesktopSessionStatus
import ru.ozero.desktop.settings.DesktopTrafficSession
import ru.ozero.desktop.settings.DesktopTrafficStatsScreen
import ru.ozero.desktop.settings.UrnetworkDesktopSettingsScreen
import ru.ozero.desktop.vpn.core.DesktopVpnController

@OptIn(ExperimentalTestApi::class)
class DesktopSessionContentTest {
    @Test
    fun `standalone ByeDPI and checked chains expose separate labels without disabling disconnect`() =
        runComposeUiTest {
            var access by mutableStateOf(DesktopHomeAccess.Local)
            var stops = 0
            setContent {
                OzeroDesktopTheme {
                    DesktopSessionContent(access, checkPolicy = true) {
                        ByeDpiDesktopSettingsScreen(
                            availability = ByeDpiScreenAvailability(true, ""),
                            state = DesktopVpnController.State.VERIFIED,
                            failure = null,
                            operationPending = false,
                            settings = DesktopByeDpiSettings(),
                            settingsError = null,
                            settingsEditable = false,
                            onSaveSettings = {},
                            onConnect = { error("already active") },
                            onDisconnect = { stops++ },
                        )
                    }
                }
            }
            onNodeWithText("Локальный режим · без внешнего VPN").assertIsDisplayed()
            onNodeWithText("Подключено").assertDoesNotExist()
            runOnIdle { access = DesktopHomeAccess.Unconfirmed }
            onNodeWithText("Доступ в интернет не подтверждён").assertIsDisplayed()
            onNodeWithText("Отключить ByeDPI").assertDoesNotExist()
            runOnIdle {
                assertEquals(0, stops)
                access = DesktopHomeAccess.Confirmed
            }
            onNodeWithText("Интернет проверен при запуске").assertIsDisplayed()
        }

    @Test
    fun `URnetwork underlay does not prove access before a successful probe`() = runComposeUiTest {
        var access by mutableStateOf(DesktopHomeAccess.Checking)
        var state by mutableStateOf(UrnetworkDesktopConnection.State.CONNECTED)
        setContent {
            OzeroDesktopTheme {
                DesktopSessionContent(access, checkPolicy = true) {
                    UrnetworkDesktopSettingsScreen(

                        connection = UrnetworkDesktopConnection.Snapshot(state, null),
                        runtimeSupported = true,

                    )
                }
            }
        }
        onNodeWithTag("urnetwork_runtime_card").assertDoesNotExist()
        runOnIdle {
            state = UrnetworkDesktopConnection.State.VERIFIED
            access = DesktopHomeAccess.Unconfirmed
        }
        onNodeWithTag("urnetwork_runtime_card").assertDoesNotExist()
        onNodeWithText("сквозной трафик подтверждён", substring = true).assertDoesNotExist()
    }

    @Test
    fun `WARP statistics preserve missing counters across access checks`() = runComposeUiTest {
        var access by mutableStateOf(DesktopHomeAccess.Checking)
        var observed: String? = null
        val now = System.currentTimeMillis()
        val row = DesktopTrafficSession(
            "warp", "WARP", now - 60_000, now, null, null, 60_000, DesktopSessionStatus.DISCONNECTED,
        )
        setContent {
            OzeroDesktopTheme {
                DesktopSessionContent(access, checkPolicy = true) {
                    val status = LocalDesktopSessionStatus.current
                    SideEffect { observed = status }
                    DesktopTrafficStatsScreen(sessions = listOf(row))
                }
            }
        }
        onNodeWithText("↓ —").assertIsDisplayed()
        onNodeWithText("Проверка подключения WARP…", substring = true).assertDoesNotExist()
        runOnIdle {
            assertEquals("Проверка подключения…", observed)
            access = DesktopHomeAccess.Unconfirmed
        }
        onNodeWithText("↑ —").assertIsDisplayed()
        runOnIdle { assertEquals("Доступ в интернет не подтверждён", observed) }
        onNodeWithText("Текущий WARP-сеанс", substring = true).assertDoesNotExist()
    }
}
