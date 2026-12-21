package ru.ozero.desktop

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.singbox.SingboxDesktopConnection
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.settings.DesktopLiveTraffic
import ru.ozero.desktop.vpn.core.DesktopVpnController

@OptIn(ExperimentalTestApi::class)
class DesktopHomeErrorCardTest {
    @Test
    fun `errors use the connection status without a details card`() = runComposeUiTest {
        setContent { HomeErrorPage(HomeErrorPageFixture(profileError = "Connection error")) }
        onNodeWithText("Ошибка").assertIsDisplayed()
        onNodeWithText("Подробнее").assertDoesNotExist()
        onNodeWithText("Скрыть").assertDoesNotExist()
        onNodeWithText("Connection error").assertDoesNotExist()
    }

    @Test
    fun `idle home has no reserved error card or engine settings button`() = runComposeUiTest {
        setContent {
            HomeErrorPage(
                HomeErrorPageFixture(
                    manualEngineId = "WARP",
                    supportedEngineIds = setOf("WARP"),
                ),
            )
        }
        onNodeWithText("Отключено").assertIsDisplayed()
        onNodeWithText("Параметры движка").assertDoesNotExist()
        onNodeWithText("Открыть настройки движка").assertDoesNotExist()
    }
}

private data class HomeErrorPageFixture(
    val profileError: String? = null,
    val connectionError: String? = null,
    val manualEngineId: String? = null,
    val engineAutoPriority: List<String> = listOf("WARP", "SINGBOX"),
    val supportedEngineIds: Set<String> = emptySet(),
    val unavailableReason: String? = null,
    val width: Dp = 460.dp,
    val height: Dp = 800.dp,
)

@Composable
private fun HomeErrorPage(
    fixture: HomeErrorPageFixture,
    homeScrollState: ScrollState = ScrollState(0),
    onConnect: () -> Unit = {},
) {
    Box(Modifier.size(fixture.width, fixture.height)) {
        OzeroDesktopTheme {
            HomePage(
                homeScrollState = homeScrollState,
                model = DesktopHomePageModel(
                    profileError = fixture.profileError,
                    session = DesktopHomePageSession(
                        connection = DesktopHomePageConnection(
                            snapshot = SingboxDesktopConnection.Snapshot(
                                state = DesktopVpnController.State.STOPPED,
                                operationPending = false,
                                disconnecting = false,
                                errorMessage = fixture.connectionError,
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
                            active = false,
                            label = null,
                            state = DesktopVpnController.State.STOPPED,
                            operationPending = false,
                        ),
                        liveTraffic = DesktopLiveTraffic.EMPTY,
                    ),
                    controls = DesktopHomePageControls(
                        manualEngineId = fixture.manualEngineId,
                        engineAutoPriority = fixture.engineAutoPriority,
                        supportedEngineIds = fixture.supportedEngineIds,
                        selectedEngineAvailable = true,
                        selectedEngineSupported = false,
                        engineIdsNeedingConfiguration = emptySet(),
                        showSwitchEngine = false,
                        unavailableReason = fixture.unavailableReason,
                    ),
                    autoConnectAtLaunch = false,
                    showCancelConnect = false,
                ),
                actions = DesktopHomePageActions(
                    onAutoConnectHandled = {},
                    onAutoConnectUnavailable = {},
                    onManualEngineSelect = { true },
                    onCancelConnect = {},
                    onConnect = onConnect,
                    onDisconnect = {},
                    onDisconnectOther = {},
                    onOpenManualEngineSettings = {},
                ),
            )
        }
    }
}
