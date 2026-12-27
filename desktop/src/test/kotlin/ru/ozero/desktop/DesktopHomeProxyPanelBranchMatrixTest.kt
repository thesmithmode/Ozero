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
import kotlin.test.assertNull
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
        onNodeWithText("Хост: 127.0.0.1").assertDoesNotExist()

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
    fun `tun never exposes its internal endpoint in wide and compact home layouts`() = runComposeUiTest {
        var width by mutableStateOf(460.dp)
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(width, 800.dp)) {
                    HomePage(
                        model = model(SocksEndpoint("127.0.0.1", 1080), DesktopVpnController.State.VERIFIED),
                        actions = actions(),
                    )
                }
            }
        }
        onNodeWithText("Хост: 127.0.0.1").assertDoesNotExist()
        runOnIdle { width = 340.dp }
        onNodeWithText("Хост: 127.0.0.1").assertDoesNotExist()
    }

    @Test
    fun `only an active proxy exposes its endpoint`() {
        val endpoint = SocksEndpoint("127.0.0.1", 1080)
        val tun = model(endpoint, DesktopVpnController.State.VERIFIED).session.connection
        val proxy = DesktopHomePageConnection(tun.snapshot, endpoint, null, proxyMode = true)
        assertNull(tun.visibleProxyEndpoint(switching = false))
        assertEquals(endpoint, proxy.visibleProxyEndpoint(switching = false))
        assertNull(proxy.visibleProxyEndpoint(switching = true))
        val stopped = model(endpoint, DesktopVpnController.State.STOPPED).session.connection
        val stoppedProxy = DesktopHomePageConnection(stopped.snapshot, endpoint, null, proxyMode = true)
        assertNull(stoppedProxy.visibleProxyEndpoint(switching = false))
    }

    @Test
    fun `verified manual proxy is identified as local socks rather than vpn`() {
        val stopped = SingboxDesktopConnection.Snapshot(
            state = DesktopVpnController.State.STOPPED, operationPending = false,
            disconnecting = false, errorMessage = null,
        )
        assertEquals(
            "Локальный SOCKS5 запущен",
            homeDesktopConnectionStatus(
                stopped, "Proxy", DesktopVpnController.State.VERIFIED, false, DesktopHomeAccess.Standard,
            ),
        )
    }

    @Test
    fun `manual proxy endpoint follows its own verified state`() {
        val endpoint = SocksEndpoint("127.0.0.1", 10818)
        val stopped = SingboxDesktopConnection.Snapshot(
            state = DesktopVpnController.State.STOPPED, operationPending = false,
            disconnecting = false, errorMessage = null,
        )
        val verified = DesktopHomePageConnection(stopped, endpoint, null, true, DesktopVpnController.State.VERIFIED)
        assertEquals(endpoint, verified.visibleProxyEndpoint(false))
        assertNull(verified.visibleProxyEndpoint(true))
        val checking = DesktopHomePageConnection(
            stopped, endpoint, null, true, DesktopVpnController.State.ACTIVE_UNVERIFIED,
        )
        assertNull(checking.visibleProxyEndpoint(false))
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
