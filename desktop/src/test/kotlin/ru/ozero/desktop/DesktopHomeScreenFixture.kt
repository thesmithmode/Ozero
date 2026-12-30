package ru.ozero.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import ru.ozero.desktop.engines.singbox.SingboxDesktopConnection
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.settings.DesktopLiveTraffic
import ru.ozero.desktop.vpn.core.DesktopVpnController

internal class DesktopHomeScreenFixture {
    var unconfiguredEngineFixture = UnconfiguredEngineFixture()
    val access = mutableStateOf(DesktopHomeAccess.Standard)

    data class WarpTrafficFixture(
        val peerHandshakeConfirmed: Boolean = false,
        val receivedBytes: Long? = null,
        val sentBytes: Long? = null,
    )

    data class UnconfiguredEngineFixture(
        val supported: Boolean = false,
        val selectionAccepted: Boolean = true,
    )

    data class GfVpnHomeFixture(
        val supported: Boolean = true,
    )

    @Composable
    @Suppress("LongParameterList")
    fun home(
        state: DesktopVpnController.State = DesktopVpnController.State.STOPPED,
        operationPending: Boolean = false,
        errorMessage: String? = null,
        profileError: String? = null,
        warpErrorMessage: String? = null,
        manualEngineId: String? = null,
        engineAutoPriority: List<String> = listOf("WARP", "SINGBOX"),
        selectedEngineAvailable: Boolean = true,
        autoConnectAtLaunch: Boolean = false,
        showCancelConnect: Boolean = false,
        compact: Boolean = false,
        otherSessionActive: Boolean = false,
        otherSessionLabel: String? = null,
        otherSessionState: DesktopVpnController.State = DesktopVpnController.State.STOPPED,
        otherSessionOperationPending: Boolean = false,
        warpState: DesktopWarpConnection.State = DesktopWarpConnection.State.STOPPED,
        warpProfileName: String? = null,
        warpTraffic: WarpTrafficFixture = WarpTrafficFixture(),
        onAutoConnectHandled: () -> Unit = {},
        onAutoConnectUnavailable: () -> Unit = {},
        onAutoConnect: () -> Unit = {},
        onManualEngineSelect: (String?) -> Unit = {},
        onUnavailableEngine: (String) -> Unit = {},
        gfVpn: GfVpnHomeFixture = GfVpnHomeFixture(),
        languageTag: String = "ru",
        onConnect: () -> Unit = {},
        onDisconnect: () -> Unit = {},
        onCancelConnect: () -> Unit = {},
        onDisconnectOther: () -> Unit = {},
    ) {
        Box(Modifier.size(if (compact) 340.dp else 460.dp, 800.dp)) {
            OzeroDesktopTheme(languageTag = languageTag) {
                startupAndHome(
                    model = DesktopHomePageModel(
                        profileError = profileError,
                        session = DesktopHomePageSession(
                            connection = homeConnection(state, operationPending, errorMessage),
                            warpSnapshot = homeWarpSnapshot(warpState, warpErrorMessage, warpProfileName, warpTraffic),
                            otherSession = DesktopHomeOtherSession(
                                active = otherSessionActive,
                                label = otherSessionLabel,
                                state = otherSessionState,
                                operationPending = otherSessionOperationPending,
                            ),
                            access = access.value,
                            liveTraffic = DesktopLiveTraffic.EMPTY,
                        ),
                        controls = DesktopHomePageControls(
                            manualEngineId = manualEngineId,
                            engineAutoPriority = engineAutoPriority,
                            selectedEngineAvailable = selectedEngineAvailable,
                            selectedEngineSupported = unconfiguredEngineFixture.supported,
                            gfVpnSupported = gfVpn.supported,
                        ),
                        autoConnectAtLaunch = autoConnectAtLaunch,
                        showCancelConnect = showCancelConnect,
                    ),
                    actions = DesktopHomePageActions(
                        onAutoConnectHandled = onAutoConnectHandled,
                        onAutoConnectUnavailable = onAutoConnectUnavailable,
                        onAutoConnect = onAutoConnect,
                        onManualEngineSelect = {
                            onManualEngineSelect(it)
                            unconfiguredEngineFixture.selectionAccepted
                        },
                        onCancelConnect = onCancelConnect,
                        onConnect = onConnect,
                        onDisconnect = onDisconnect,
                        onDisconnectOther = onDisconnectOther,
                        onOpenManualEngineSettings = onUnavailableEngine,
                    ),
                )
            }
        }
    }

    @Composable
    private fun startupAndHome(model: DesktopHomePageModel, actions: DesktopHomePageActions) {
        DesktopStartupAutoConnect(model, actions)
        HomePage(model = model, actions = actions)
    }

    private fun homeConnection(
        state: DesktopVpnController.State,
        operationPending: Boolean,
        errorMessage: String?,
    ): DesktopHomePageConnection = DesktopHomePageConnection(
        snapshot = SingboxDesktopConnection.Snapshot(
            state = state,
            operationPending = operationPending,
            disconnecting = false,
            errorMessage = errorMessage,
        ),
        activeProxyEndpoint = null,
        ipMetadata = null,
    )

    private fun homeWarpSnapshot(
        state: DesktopWarpConnection.State,
        errorMessage: String?,
        profileName: String?,
        traffic: WarpTrafficFixture,
    ): DesktopWarpConnection.Snapshot = DesktopWarpConnection.Snapshot(
        state = state,
        operationPending = false,
        errorMessage = errorMessage,
        activeProfileName = profileName,
        peerHandshakeConfirmed = traffic.peerHandshakeConfirmed,
        receivedBytes = traffic.receivedBytes,
        sentBytes = traffic.sentBytes,
    )
}
