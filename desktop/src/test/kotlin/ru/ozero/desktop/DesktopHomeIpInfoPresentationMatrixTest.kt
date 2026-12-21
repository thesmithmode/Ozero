package ru.ozero.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime
import ru.ozero.desktop.engines.singbox.SingboxDesktopConnection
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.settings.DesktopLiveTraffic
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.routing.DesktopRoutingAction
import ru.ozero.desktop.vpn.routing.DesktopRoutingPolicy

@OptIn(ExperimentalTestApi::class)
class DesktopHomeIpInfoPresentationMatrixTest {
    @Test
    fun `ip card handles unavailable data optional location and country flag forms`() = runComposeUiTest {
        var metadata by mutableStateOf<DesktopConnectionIpMetadata?>(null)
        var refreshes = 0
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(360.dp, 640.dp)) {
                    HomePage(model = model(metadata), actions = actions { refreshes++ })
                }
            }
        }

        onNodeWithText("Выходной узел").assertDoesNotExist()
        metadata = DesktopConnectionIpMetadata("WARP", null, session = policySession)
        waitForIdle()
        onNodeWithText("Выходной узел").assertExists()
        onNodeWithText("Не удалось получить IP: IP не определён").assertExists()
        onNodeWithText("Обновить").performClick()
        assertEquals(1, refreshes)

        metadata = DesktopConnectionIpMetadata("WARP", null, loading = true, session = policySession)
        waitForIdle()
        onNodeWithText("Определяем IP…").assertExists()
        onNodeWithText("Обновить").assertDoesNotExist()
        onNodeWithText("Выходной узел").assertHasNoClickAction()

        metadata = info(null)
        waitForIdle()
        onNodeWithText("203.0.113.7").assertExists()
        onNodeWithText("Выходной узел").assertHasClickAction().performClick()
        assertEquals(2, refreshes)
        onNodeWithText("Austin, United States").assertDoesNotExist()
        // Android IpCardExitNodeValue: a known IP without country still shows «Страна неизвестна».
        onNodeWithText("Страна неизвестна").assertExists()

        metadata = info("US", city = "Austin", country = "United States")
        waitForIdle()
        onNodeWithText("Austin, United States").assertExists()
        onNodeWithText("🇺🇸").assertExists()

        metadata = info("us", city = "Austin")
        waitForIdle()
        onNodeWithText("🇺🇸").assertExists()
        onNodeWithText("Austin, Страна неизвестна").assertExists()

        metadata = info("U1")
        waitForIdle()
        onNodeWithText("🏳").assertExists()

        metadata = info("U", country = "Onlyland")
        waitForIdle()
        onNodeWithText("U").assertDoesNotExist()
        onNodeWithText("Onlyland").assertExists()

        metadata = info("1!", country = null)
        waitForIdle()
        onNodeWithText("🏳").assertExists()
        onNodeWithText("Onlyland").assertDoesNotExist()
        onNodeWithText("Страна неизвестна").assertExists()
    }

    private val policySession = DesktopPolicyRuntime.PolicySession(
        DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, emptyList()),
        "WARP",
        "1.1.1.1",
    )

    private fun info(
        countryCode: String?,
        city: String? = null,
        country: String? = null,
    ) = DesktopConnectionIpMetadata(
        "WARP",
        DesktopIpInfo("203.0.113.7", country, countryCode, city),
        session = policySession,
    )

    private fun model(metadata: DesktopConnectionIpMetadata?) = DesktopHomePageModel(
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
                ipMetadata = metadata,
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
            access = DesktopHomeAccess.Confirmed,
        ),
        controls = DesktopHomePageControls(
            manualEngineId = null,
            engineAutoPriority = emptyList(),
            selectedEngineAvailable = true,
            selectedEngineSupported = false,
        ),
        autoConnectAtLaunch = false,
        showCancelConnect = false,
    )

    private fun actions(onRefresh: () -> Unit = {}) = DesktopHomePageActions(
        onAutoConnectHandled = {},
        onAutoConnectUnavailable = {},
        onManualEngineSelect = { true },
        onCancelConnect = {},
        onConnect = {},
        onDisconnect = {},
        onDisconnectOther = {},
        onOpenManualEngineSettings = {},
        onRefreshIp = onRefresh,
    )
}
