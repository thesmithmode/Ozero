package ru.ozero.desktop

import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.performClick
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopConnection
import ru.ozero.desktop.engines.singbox.SingboxDesktopConnection
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.settings.DesktopLiveTraffic
import ru.ozero.desktop.settings.DesktopByeDpiSettings
import ru.ozero.desktop.settings.DesktopSessionStatus
import ru.ozero.desktop.settings.DesktopTrafficSession
import ru.ozero.desktop.settings.DesktopTrafficStatsScreen
import ru.ozero.desktop.settings.UrnetworkDesktopSettingsScreen
import ru.ozero.desktop.vpn.core.DesktopVpnController

@OptIn(ExperimentalTestApi::class)
class DesktopSessionContentTest {
    @Test
    fun `Home displays each access state and keeps the owning session stoppable`() = runComposeUiTest {
        var access by mutableStateOf(DesktopHomeAccess.Standard)
        var stops = 0
        setContent {
            OzeroDesktopTheme {
                DesktopSessionContent(access, checkPolicy = true) {
                    HomePage(
                        model = DesktopHomePageModel(
                            profileError = null,
                            session = DesktopHomePageSession(
                                connection = DesktopHomePageConnection(
                                    snapshot = SingboxDesktopConnection.Snapshot(
                                        state = DesktopVpnController.State.STOPPED,
                                        operationPending = false,
                                        disconnecting = false,
                                        errorMessage = null,
                                    ),
                                    activeProxyEndpoint = null,
                                    ipMetadata = null,
                                ),
                                warpSnapshot = DesktopWarpConnection.Snapshot(
                                    state = DesktopWarpConnection.State.STOPPED,
                                    operationPending = false,
                                    errorMessage = null,
                                    activeProfileName = null,
                                    peerHandshakeConfirmed = false,
                                    receivedBytes = null,
                                    sentBytes = null,
                                ),
                                otherSession = DesktopHomeOtherSession(
                                    active = true,
                                    label = if (access == DesktopHomeAccess.Local) "ByeDPI" else "Opera",
                                    state = DesktopVpnController.State.VERIFIED,
                                    operationPending = false,
                                ),
                                liveTraffic = DesktopLiveTraffic.EMPTY,
                                access = access,
                                switching = false,
                                switchingFrom = null,
                            ),
                            controls = DesktopHomePageControls(
                                manualEngineId = null,
                                engineAutoPriority = emptyList(),
                                selectedEngineAvailable = true,
                                selectedEngineSupported = false,
                            ),
                            autoConnectAtLaunch = false,
                            showCancelConnect = false,
                            progress = null,
                            failureCleanupComplete = false,
                        ),
                        actions = DesktopHomePageActions(
                            onAutoConnectHandled = {}, onAutoConnectUnavailable = {},
                            onManualEngineSelect = { true }, onCancelConnect = {}, onConnect = {},
                            onDisconnect = {}, onDisconnectOther = { stops++ },
                            onOpenManualEngineSettings = {}, onRefreshIp = {},
                        ),
                    )
                }
            }
        }
        listOf(
            Triple(DesktopHomeAccess.Standard, "Подключено", "Opera"),
            Triple(DesktopHomeAccess.Checking, "Подключение…", "Opera"),
            Triple(DesktopHomeAccess.Recovering, "Переподключение…", "Opera"),
            Triple(DesktopHomeAccess.RecoveryExhausted, "Ошибка", "Opera"),
            Triple(DesktopHomeAccess.Confirmed, "Подключено", "Opera"),
            Triple(DesktopHomeAccess.Unconfirmed, "Подключение…", "Opera"),
            Triple(DesktopHomeAccess.Failed, "Ошибка", "Opera"),
            Triple(DesktopHomeAccess.Local, "Подключение…", "ByeDPI"),
        ).forEach { (state, title, owner) ->
            runOnIdle { access = state }
            onNodeWithText(title).assertIsDisplayed()
            onNodeWithTag(HOME_STATUS_SUBTITLE_TEST_TAG).assertTextEquals(owner)
            val stop = if (state == DesktopHomeAccess.Local) "Остановить ByeDPI" else "Отключить VPN"
            onNodeWithContentDescription(stop).assertIsEnabled().performClick()
        }
        runOnIdle { assertEquals(8, stops) }
    }

    @Test
    fun `ByeDPI settings receives access status without adding runtime controls`() =
        runComposeUiTest {
            var access by mutableStateOf(DesktopHomeAccess.Local)
            var checkPolicy by mutableStateOf(true)
            var observed: String? = null
            var stops = 0
            setContent {
                OzeroDesktopTheme {
                    DesktopSessionContent(access, checkPolicy = checkPolicy) {
                        val status = LocalDesktopSessionStatus.current
                        SideEffect { observed = status }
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
            val statuses = listOf(
                DesktopHomeAccess.Local to "Локальный режим · без внешнего VPN",
                DesktopHomeAccess.Confirmed to "Интернет проверен при запуске",
                DesktopHomeAccess.Failed to "Ошибка соединения",
                DesktopHomeAccess.Recovering to "Восстановление: проверка сети…",
                DesktopHomeAccess.Checking to "Проверка подключения…",
                DesktopHomeAccess.Unconfirmed to "Доступ в интернет не подтверждён",
                DesktopHomeAccess.RecoveryExhausted to "Доступ в интернет не подтверждён",
                DesktopHomeAccess.Standard to "Доступ в интернет не подтверждён",
            )
            for ((value, label) in statuses) {
                runOnIdle { access = value }
                runOnIdle { assertEquals(label, observed) }
                onNodeWithText(label).assertDoesNotExist()
            }
            onNodeWithText("Подключено").assertDoesNotExist()
            onNodeWithText("Отключить ByeDPI").assertDoesNotExist()
            runOnIdle {
                assertEquals(0, stops)
                checkPolicy = false
            }
            runOnIdle { assertEquals(null, observed) }
            runOnIdle { access = DesktopHomeAccess.Local }
            runOnIdle { assertEquals("Локальный режим · без внешнего VPN", observed) }
            onNodeWithTag("byedpi_mode_segmented").assertIsDisplayed()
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
