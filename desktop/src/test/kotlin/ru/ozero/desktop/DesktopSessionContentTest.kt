package ru.ozero.desktop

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
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.settings.DesktopByeDpiSettings
import ru.ozero.desktop.settings.DesktopTrafficStatsScreen
import ru.ozero.desktop.settings.UrnetworkDesktopSettingsScreen
import ru.ozero.desktop.vpn.core.DesktopVpnController

@OptIn(ExperimentalTestApi::class)
class DesktopSessionContentTest {
    @Test
    fun `standalone ByeDPI and checked chains provide distinct status without duplicating it in settings`() =
        runComposeUiTest {
            var access by mutableStateOf(DesktopHomeAccess.Local)
            var sessionStatus: String? = null
            var stops = 0
            setContent {
                OzeroDesktopTheme {
                    DesktopSessionContent(access, checkPolicy = true) {
                        sessionStatus = LocalDesktopSessionStatus.current
                        ByeDpiDesktopSettingsScreen(
                            available = true,
                            unavailableReason = "",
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
            runOnIdle { assertEquals("Локальный режим · без внешнего VPN", sessionStatus) }
            onNodeWithText("Локальный режим · без внешнего VPN").assertDoesNotExist()
            onNodeWithText("Подключено").assertDoesNotExist()
            runOnIdle { access = DesktopHomeAccess.Unconfirmed }
            runOnIdle { assertEquals("Доступ в интернет не подтверждён", sessionStatus) }
            onNodeWithText("Доступ в интернет не подтверждён").assertDoesNotExist()
            onNodeWithText("Отключить ByeDPI").assertDoesNotExist()
            runOnIdle {
                assertEquals(0, stops)
                access = DesktopHomeAccess.Confirmed
            }
            runOnIdle { assertEquals("Интернет проверен при запуске", sessionStatus) }
            onNodeWithText("Интернет проверен при запуске").assertDoesNotExist()
        }

    @Test
    fun `URnetwork underlay does not prove access before a successful probe`() = runComposeUiTest {
        var access by mutableStateOf(DesktopHomeAccess.Checking)
        var state by mutableStateOf(UrnetworkDesktopConnection.State.CONNECTED)
        setContent {
            OzeroDesktopTheme {
                DesktopSessionContent(access, checkPolicy = true) {
                    UrnetworkDesktopSettingsScreen(
                        termsAccepted = true,
                        connection = UrnetworkDesktopConnection.Snapshot(state, null),
                        runtimeSupported = true,
                        onAcceptTerms = { error("already accepted") },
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
    fun `WARP statistics distinguish missing counters from a successful probe`() = runComposeUiTest {
        var state by mutableStateOf(DesktopWarpConnection.State.ACTIVE_UNVERIFIED)
        var access by mutableStateOf(DesktopHomeAccess.Standard)
        setContent {
            OzeroDesktopTheme {
                DesktopSessionContent(access, checkPolicy = true) {
                    DesktopTrafficStatsScreen(
                        sessions = emptyList(),
                        liveWarpSnapshot = DesktopWarpConnection.Snapshot(
                            state = state,
                            operationPending = false,
                            errorMessage = null,
                            activeProfileName = null,
                            peerHandshakeConfirmed = true,
                            receivedBytes = null,
                            sentBytes = null,
                        ),
                    )
                }
            }
        }
        onNodeWithText("Проверка подключения WARP…", substring = true).assertIsDisplayed()
        onNodeWithText("Текущий WARP-сеанс подключён", substring = true).assertDoesNotExist()
        runOnIdle {
            state = DesktopWarpConnection.State.VERIFIED
            access = DesktopHomeAccess.Unconfirmed
        }
        onNodeWithText("WARP · Доступ в интернет не подтверждён. Счётчики трафика недоступны.").assertIsDisplayed()
    }
}
