package ru.ozero.desktop

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runComposeUiTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopConnection
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.settings.DesktopByeDpiSettings
import ru.ozero.desktop.settings.DesktopMasterDnsSettingsScreen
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
            onNodeWithText("Локальный режим · без внешнего VPN").assertIsDisplayed()
            onNodeWithText("Подключено").assertDoesNotExist()
            runOnIdle { access = DesktopHomeAccess.Unconfirmed }
            onNodeWithText("Доступ в интернет не подтверждён").assertIsDisplayed()
            onNodeWithText("Отключить ByeDPI").performScrollTo().assertIsEnabled().performClick()
            runOnIdle {
                assertEquals(1, stops)
                access = DesktopHomeAccess.Confirmed
            }
            onNodeWithText("Интернет проверен при запуске").assertIsDisplayed()
        }

    @Test
    fun `MasterDNS retains cleanup action without advertising external verification`() = runComposeUiTest {
        var stops = 0
        setContent {
            OzeroDesktopTheme {
                DesktopSessionContent(DesktopHomeAccess.Unconfirmed, checkPolicy = true) {
                    DesktopMasterDnsSettingsScreen(
                        configToml = "",
                        resolvers = emptyList(),
                        autoEnabled = false,
                        error = null,
                        state = DesktopVpnController.State.VERIFIED,
                        operationPending = false,
                        onSave = { _, _ -> },
                        onAutoEnabled = {},
                        onConnect = { error("already active") },
                        onDisconnect = { stops++ },
                    )
                }
            }
        }
        onNodeWithText("Доступ в интернет не подтверждён").assertIsDisplayed()
        onNodeWithText("Подключено; внешний трафик проверен").assertDoesNotExist()
        onNodeWithText("Отключить MasterDNS").assertIsEnabled().performClick()
        runOnIdle { assertEquals(1, stops) }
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
        onNodeWithText("Сеанс: Проверка подключения…").assertIsDisplayed()
        runOnIdle {
            state = UrnetworkDesktopConnection.State.VERIFIED
            access = DesktopHomeAccess.Unconfirmed
        }
        onNodeWithText("Сеанс: Доступ в интернет не подтверждён").assertIsDisplayed()
        onNodeWithText("сквозной трафик подтверждён", substring = true).assertDoesNotExist()
        runOnIdle { access = DesktopHomeAccess.Confirmed }
        onNodeWithText("Сеанс: Интернет проверен при запуске").assertIsDisplayed()
        runOnIdle { state = UrnetworkDesktopConnection.State.STOPPED }
        onNodeWithText("Сеанс: отключён").assertIsDisplayed()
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
