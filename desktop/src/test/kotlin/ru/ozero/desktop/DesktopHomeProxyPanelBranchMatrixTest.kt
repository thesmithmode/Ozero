package ru.ozero.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import ru.ozero.desktop.engines.singbox.SingboxDesktopConnection
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.settings.DesktopLiveTraffic
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.forwarder.SocksEndpoint

@OptIn(ExperimentalTestApi::class)
class DesktopHomeProxyPanelBranchMatrixTest {
    @Test
    fun `large text preserves cancel and recovery actions as proxy state changes`() = runComposeUiTest {
        var state by mutableStateOf(DesktopVpnController.State.STARTING)
        var endpoint by mutableStateOf<SocksEndpoint?>(SocksEndpoint("127.0.0.1", 1080))
        var cleanupComplete by mutableStateOf(false)
        val events = mutableListOf<String>()
        setContent {
            OzeroDesktopTheme {
                CompositionLocalProvider(LocalDensity provides Density(1f, 1.5f)) {
                    Box(Modifier.size(460.dp, 800.dp)) {
                        HomePage(
                            model = model(endpoint, state, cleanupComplete),
                            actions = actions(
                                onCancel = { events += "cancel" },
                                onConnect = { events += "connect" },
                                onDisconnect = { events += "disconnect" },
                            ),
                        )
                    }
                }
            }
        }

        onNodeWithText("Подключение…").assertExists()
        onNodeWithContentDescription("Отменить подключение").performScrollTo().performClick()
        assertEquals(listOf("cancel"), events)
        onNodeWithText("Хост: 127.0.0.1").assertExists()

        runOnIdle {
            state = DesktopVpnController.State.FAILED
            endpoint = null
        }
        waitForIdle()
        onNodeWithText("Ошибка").assertExists()
        onNodeWithText("Внутренний вход TUN").assertDoesNotExist()
        onNodeWithContentDescription("Отключить VPN").performScrollTo().performClick()
        runOnIdle { cleanupComplete = true }
        waitForIdle()
        onNodeWithContentDescription("Подключить VPN").performScrollTo().performClick()
        assertEquals(listOf("cancel", "disconnect", "connect"), events)
    }

    @Test
    fun `proxy endpoint card follows endpoint presence in wide and compact home layouts`() = runComposeUiTest {
        var endpoint by mutableStateOf<SocksEndpoint?>(null)
        var width by mutableStateOf(460.dp)
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(width, 800.dp)) {
                    HomePage(model = model(endpoint), actions = actions())
                }
            }
        }

        onNodeWithText("Внутренний вход TUN").assertDoesNotExist()
        endpoint = SocksEndpoint("127.0.0.1", 1080)
        waitForIdle()
        onNodeWithText("Внутренний вход TUN").assertExists()
        onNodeWithText("Локальный SOCKS5 запущен").assertDoesNotExist()
        onNodeWithText("Настраивать прокси в приложениях не нужно.", substring = true).assertExists()
        onNodeWithText("Укажи эти данные", substring = true).assertDoesNotExist()
        onNodeWithText("Тип: SOCKS5").assertExists()
        onNodeWithText("Хост: 127.0.0.1").assertExists()
        onNodeWithText("Порт: 1080").assertExists()
        onNodeWithText("Копировать адрес").assertExists()

        width = 340.dp
        waitForIdle()
        onNodeWithText("Тип: SOCKS5").assertExists()
        onNodeWithText("Хост: 127.0.0.1").assertExists()
        onNodeWithText("Порт: 1080").assertExists()
        onNodeWithText("Копировать адрес").assertExists()

        width = 360.dp
        endpoint = SocksEndpoint("::1", 2080)
        waitForIdle()
        onNodeWithText("Хост: ::1").assertExists()
        onNodeWithText("Порт: 2080").assertExists()
        onNodeWithText("Копировать адрес").assertExists()

        endpoint = null
        waitForIdle()
        onNodeWithText("Внутренний вход TUN").assertDoesNotExist()
    }

    private fun model(
        endpoint: SocksEndpoint?,
        state: DesktopVpnController.State = DesktopVpnController.State.STOPPED,
        cleanupComplete: Boolean = false,
    ) = DesktopHomePageModel(
        profileError = null,
        session = DesktopHomePageSession(
            connection = DesktopHomePageConnection(
                snapshot = SingboxDesktopConnection.Snapshot(
                    state = state,
                    operationPending = state == DesktopVpnController.State.STARTING,
                    disconnecting = false,
                    errorMessage = null,
                ),
                activeProxyEndpoint = endpoint,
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
                active = false,
                label = null,
                state = DesktopVpnController.State.STOPPED,
                operationPending = false,
            ),
            liveTraffic = DesktopLiveTraffic.EMPTY,
        ),
        controls = DesktopHomePageControls(
            manualEngineId = null,
            engineAutoPriority = emptyList(),
            selectedEngineAvailable = true,
            selectedEngineSupported = false,
        ),
        autoConnectAtLaunch = false,
        showCancelConnect = state == DesktopVpnController.State.STARTING,
        failureCleanupComplete = cleanupComplete,
    )

    private fun actions(
        onCancel: () -> Unit = {},
        onConnect: () -> Unit = {},
        onDisconnect: () -> Unit = {},
    ) = DesktopHomePageActions(
        onAutoConnectHandled = {},
        onAutoConnectUnavailable = {},
        onManualEngineSelect = { true },
        onCancelConnect = onCancel,
        onConnect = onConnect,
        onDisconnect = onDisconnect,
        onDisconnectOther = {},
        onOpenManualEngineSettings = {},
    )
}
