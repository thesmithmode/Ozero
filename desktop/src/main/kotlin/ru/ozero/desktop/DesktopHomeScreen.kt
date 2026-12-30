package ru.ozero.desktop

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import kotlinx.coroutines.delay
import ru.ozero.app.ui.HomeEnginePhase
import ru.ozero.app.ui.components.SharedHomeScreen
import ru.ozero.app.ui.components.ExitNodeStatus
import ru.ozero.app.ui.components.HomeConnectionStatusModel
import ru.ozero.app.ui.components.HomeDock
import ru.ozero.app.ui.components.HomeIpModel
import ru.ozero.app.ui.components.HomeProxyModel
import ru.ozero.app.ui.components.HomePowerControl
import ru.ozero.app.ui.components.HomeCardsModel
import ru.ozero.app.ui.components.PowerDiscState
import ru.ozero.app.ui.resolveHomeStatusEngine
import ru.ozero.commonnet.CountryFlag
import ru.ozero.desktop.engines.singbox.SingboxDesktopConnection
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.settings.desktopCanSelectEngine
import ru.ozero.desktop.settings.DesktopEngineChipsRow
import ru.ozero.desktop.settings.DesktopEngineOption
import ru.ozero.desktop.settings.DesktopLiveTraffic
import ru.ozero.desktop.settings.desktopHomeTrafficModel
import ru.ozero.desktop.settings.desktopString
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.forwarder.SocksEndpoint

internal const val HOME_STATUS_SUBTITLE_TEST_TAG = "desktop-home-status-subtitle"

@Composable
internal fun HomePage(
    modifier: Modifier = Modifier,
    model: DesktopHomePageModel,
    actions: DesktopHomePageActions,
    homeScrollState: ScrollState = LocalDesktopAppUiOverrides.current.homeScrollState ?: rememberScrollState(),
    dock: HomeDock? = null,
) {
    val connection = model.session.connection
    val connectionSnapshot = connection.snapshot
    val engineAutoPriority = model.controls.engineAutoPriority
    val onManualEngineSelect = actions.onManualEngineSelect
    val idle = connectionSnapshot.state == DesktopVpnController.State.STOPPED
    val engineScroll = rememberScrollState()
    SharedHomeScreen(
        modifier = modifier,
        scrollState = homeScrollState,
        status = homeStatus(model),
        power = homePowerControl(model, actions, idle),
        cards = desktopHomeCardsModel(model.session, actions.onRefreshIp),
        engineSelector = { compact ->
            DesktopEngineChipsRow(
                selectedEngineId = model.controls.uiSelectedEngineId,
                engineOrder = engineAutoPriority,
                onSelect = { engineId ->
                    if (engineId != null && !desktopCanSelectEngine(engineId, model.controls.gfVpnSupported)) {
                        actions.onOpenManualEngineSettings(engineId)
                    } else {
                        onManualEngineSelect(engineId)
                    }
                },
                modifier = Modifier.fillMaxWidth(),
                scrollState = engineScroll,
                showScrollbar = true,
                thinScrollbar = !compact,
            )
        },
        dock = dock,
        engineSliderVisible = true,
    )
}

@Composable
private fun homeStatus(model: DesktopHomePageModel): HomeConnectionStatusModel {
    val connection = model.session.connection.snapshot
    return homeDesktopConnectionStatusModel(
        connection,
        model.session.otherSession.label,
        model.session.otherSession.state,
        model.session.otherSession.operationPending,
        model.session.access,
        model.session.switching,
        model.session.switchingFrom,
        hasError = listOfNotNull(
            model.profileError,
            connection.errorMessage,
            model.session.warpSnapshot.errorMessage,
        ).isNotEmpty(),
    )
}

@Composable
internal fun DesktopStartupAutoConnect(
    model: DesktopHomePageModel,
    actions: DesktopHomePageActions,
) {
    val latestEngineAvailability by rememberUpdatedState(model.controls.selectedEngineAvailable)
    val latestActions by rememberUpdatedState(actions)
    LaunchedEffect(model.autoConnectAtLaunch) {
        if (!model.autoConnectAtLaunch) return@LaunchedEffect
        repeat(40) {
            if (latestEngineAvailability) {
                latestActions.onAutoConnectHandled()
                latestActions.onAutoConnect()
                return@LaunchedEffect
            }
            delay(250)
        }
        latestActions.onAutoConnectHandled()
        latestActions.onAutoConnectUnavailable()
    }
}

internal fun DesktopHomePageModel.powerAction() = desktopPowerAction(
    idle = session.connection.snapshot.state == DesktopVpnController.State.STOPPED || retryableFailure(),
    otherActive = session.otherSession.active && !retryableFailure(),
    pending = session.connection.snapshot.operationPending || session.otherSession.operationPending,
    cancel = showCancelConnect,
    canStart = controls.selectedEngineAvailable || controls.selectedEngineSupported || controls.manualEngineId != null,
)

private fun DesktopHomePageModel.retryableFailure(): Boolean {
    if (!failureCleanupComplete) return false
    val connection = session.connection.snapshot.state
    val other = session.otherSession
    return if (other.active) {
        other.state == DesktopVpnController.State.FAILED && connection == DesktopVpnController.State.STOPPED
    } else {
        connection == DesktopVpnController.State.FAILED
    }
}

@Composable
private fun homePowerControl(
    model: DesktopHomePageModel,
    actions: DesktopHomePageActions,
    idle: Boolean,
): HomePowerControl {
    val connectionSnapshot = model.session.connection.snapshot
    val otherSessionActive = model.session.otherSession.active
    val action = model.powerAction()
    val powerDiscState = if (!otherSessionActive) {
        connectionSnapshot.powerDiscState()
    } else {
        model.session.otherSession.state.toDesktopPowerDiscState(model.session.otherSession.operationPending)
    }
    val willDisconnect = (!idle || otherSessionActive) && !model.retryableFailure()
    return HomePowerControl(
        state = model.session.access.powerState(powerDiscState).toSharedPowerDiscState(),
        enabled = action.enabled,
        onClick = { action.perform(actions, actions.onConnect) },
        description = when {
            model.showCancelConnect -> desktopString("desktop_cancel_connect")
            model.session.access == DesktopHomeAccess.Local && willDisconnect -> desktopString("desktop_stop_byedpi")
            willDisconnect -> desktopString("a11y_disconnect_button")
            else -> desktopString("a11y_connect_button")
        },
        logo = BitmapPainter(OzeroDesktopLogo.bitmap),
    )
}

@Composable
private fun desktopHomeCardsModel(session: DesktopHomePageSession, onRefreshIp: () -> Unit): HomeCardsModel {
    val connectionIpMetadata = session.connection.ipMetadata
    val liveTraffic = session.liveTraffic
    val endpoint = session.connection.visibleProxyEndpoint(session.switching)
    val connection = session.connection.snapshot
    val other = session.otherSession
    val warp = session.warpSnapshot
    val connectionStopped = connection.state == DesktopVpnController.State.STOPPED && !connection.operationPending
    val otherStopped = !other.active && !other.operationPending && other.state == DesktopVpnController.State.STOPPED
    val warpStopped = warp.state == DesktopWarpConnection.State.STOPPED && !warp.operationPending
    val standard = session.access == DesktopHomeAccess.Standard && !session.switching
    val stopped = standard && connectionStopped && otherStopped && warpStopped
    val clipboard = LocalClipboardManager.current
    return HomeCardsModel(
        killswitchText = null,
        stagnationText = null,
        degradedText = null,
        degradedHint = null,
        ip = connectionIpMetadata?.let { metadata ->
            val refreshable =
                session.access == DesktopHomeAccess.Confirmed && metadata.session != null && !metadata.loading
            desktopIpModel(metadata, if (refreshable) onRefreshIp else null)
        },
        proxy = endpoint?.let { desktopProxyModel(it) },
        onCopyProxy = { clipboard.setText(AnnotatedString(it)) },
        traffic = desktopHomeTrafficModel(liveTraffic, showIdleChart = stopped),
    )
}

internal class DesktopHomePageModel(
    val profileError: String?,
    val session: DesktopHomePageSession,
    val controls: DesktopHomePageControls,
    val autoConnectAtLaunch: Boolean,
    val showCancelConnect: Boolean,
    val failureCleanupComplete: Boolean = false,
    val progress: DesktopConnectProgress? = null,
    val policyGuidance: String? = null,
)

internal class DesktopHomePageConnection(
    val snapshot: SingboxDesktopConnection.Snapshot,
    val activeProxyEndpoint: SocksEndpoint?,
    val ipMetadata: DesktopConnectionIpMetadata?,
    val proxyMode: Boolean = false,
    val proxyState: DesktopVpnController.State = snapshot.state,
)

internal fun DesktopHomePageConnection.visibleProxyEndpoint(switching: Boolean): SocksEndpoint? =
    activeProxyEndpoint?.takeIf {
        proxyMode &&
            !switching &&
            proxyState == DesktopVpnController.State.VERIFIED &&
            !snapshot.disconnecting &&
            it.port in 1..65535
    }

internal class DesktopHomePageSession(
    val connection: DesktopHomePageConnection,
    val warpSnapshot: DesktopWarpConnection.Snapshot,
    val otherSession: DesktopHomeOtherSession,
    val liveTraffic: DesktopLiveTraffic,
    val access: DesktopHomeAccess = DesktopHomeAccess.Standard,
    val switching: Boolean = false,
    val switchingFrom: String? = null,
)

internal class DesktopHomeOtherSession(
    val active: Boolean,
    val label: String?,
    val state: DesktopVpnController.State,
    val operationPending: Boolean,
)

internal class DesktopHomePageControls(
    val manualEngineId: String?,
    val engineAutoPriority: List<String>,
    val selectedEngineAvailable: Boolean,
    val selectedEngineSupported: Boolean,
    val uiSelectedEngineId: String? = manualEngineId,
    val gfVpnSupported: Boolean = true,
)

internal class DesktopHomePageActions(
    val onAutoConnectHandled: () -> Unit,
    val onAutoConnectUnavailable: () -> Unit,
    val onManualEngineSelect: (String?) -> Boolean,
    val onCancelConnect: () -> Unit,
    val onConnect: () -> Unit,
    val onDisconnect: () -> Unit,
    val onDisconnectOther: () -> Unit,
    val onOpenManualEngineSettings: (String) -> Unit,
    val onAutoConnect: () -> Unit = {},
    val onRefreshIp: () -> Unit = {},
)

@Composable
private fun desktopIpModel(
    metadata: DesktopConnectionIpMetadata,
    onRefresh: (() -> Unit)?,
): HomeIpModel {
    val info = metadata.info
    val status = when {
        metadata.loading -> ExitNodeStatus.Loading
        info == null -> ExitNodeStatus.Error(desktopString("ip_card_error", desktopString("desktop_ip_unknown")))
        else -> ExitNodeStatus.Value(
            info.ip, info.country, info.city,
            info.countryCode?.takeIf { it.length == 2 }?.let(CountryFlag::emoji),
        )
    }
    return HomeIpModel(
        title = desktopString("ip_card_title"), status = status,
        loadingText = desktopString("ip_card_loading"), refreshText = desktopString("ip_card_refresh"),
        unknownText = desktopString("ip_card_country_unknown"), onRefresh = onRefresh,
    )
}

@Composable
private fun desktopProxyModel(endpoint: SocksEndpoint): HomeProxyModel = HomeProxyModel(
    title = desktopString("main_proxy_endpoint_title"), type = desktopString("main_proxy_endpoint_type"),
    host = desktopString("main_proxy_endpoint_host").replace("127.0.0.1", endpoint.host),
    port = desktopString("main_proxy_endpoint_port", endpoint.port),
    copyLabel = desktopString("main_proxy_endpoint_copy"), hint = desktopString("main_proxy_endpoint_hint"),
    copyValue = "${endpoint.host}:${endpoint.port}",
)

@Composable
private fun homeDesktopConnectionStatusModel(
    snapshot: SingboxDesktopConnection.Snapshot,
    otherSessionLabel: String?,
    otherSessionState: DesktopVpnController.State,
    otherSessionOperationPending: Boolean,
    access: DesktopHomeAccess,
    switching: Boolean,
    switchingFrom: String?,
    hasError: Boolean,
): HomeConnectionStatusModel {
    val status = if (switching) {
        "Переключение…"
    } else if (hasError && snapshot.state == DesktopVpnController.State.STOPPED && otherSessionLabel == null) {
        "Ошибка"
    } else {
        homeDesktopConnectionStatus(
            snapshot,
            otherSessionLabel,
            otherSessionState,
            otherSessionOperationPending,
            access,
        )
    }
    val engine = otherSessionLabel ?: DesktopEngineOption.SINGBOX.name
    val phase = homeDesktopEnginePhase(snapshot, otherSessionLabel, otherSessionState, otherSessionOperationPending)
    val subtitle = if (access == DesktopHomeAccess.Local && !switching) {
        "ByeDPI"
    } else {
        resolveHomeStatusEngine(phase, engine, switching, switchingFrom)
    }
    return HomeConnectionStatusModel(
        title = desktopHomeStatusKey(status)?.let { desktopString(it) } ?: status,
        subtitle = subtitle,
        hideOutgoingSemantics = true,
        subtitleTestTag = HOME_STATUS_SUBTITLE_TEST_TAG,
    )
}

private fun homeDesktopEnginePhase(
    snapshot: SingboxDesktopConnection.Snapshot,
    otherSessionLabel: String?,
    otherSessionState: DesktopVpnController.State,
    otherSessionOperationPending: Boolean,
): HomeEnginePhase {
    val state = if (otherSessionLabel != null) otherSessionState else snapshot.state
    val pending = if (otherSessionLabel != null) otherSessionOperationPending else snapshot.operationPending
    return when {
        otherSessionLabel == null && snapshot.disconnecting -> HomeEnginePhase.Disconnecting
        state == DesktopVpnController.State.STOPPED && pending -> HomeEnginePhase.Connecting
        else -> when (state) {
            DesktopVpnController.State.STOPPED -> HomeEnginePhase.Idle
            DesktopVpnController.State.STARTING -> HomeEnginePhase.Connecting
            DesktopVpnController.State.ACTIVE_UNVERIFIED -> HomeEnginePhase.Probing
            DesktopVpnController.State.VERIFIED -> HomeEnginePhase.Connected
            DesktopVpnController.State.STOPPING -> HomeEnginePhase.Disconnecting
            DesktopVpnController.State.FAILED -> HomeEnginePhase.Failed
        }
    }
}

internal fun homeDesktopConnectionStatus(
    snapshot: SingboxDesktopConnection.Snapshot,
    otherSessionLabel: String?,
    otherSessionState: DesktopVpnController.State,
    otherSessionOperationPending: Boolean,
    access: DesktopHomeAccess,
): String {
    when (access) {
        DesktopHomeAccess.Failed, DesktopHomeAccess.RecoveryExhausted -> return "Ошибка"
        DesktopHomeAccess.Recovering -> return "Переподключение…"
        DesktopHomeAccess.Checking, DesktopHomeAccess.Unconfirmed -> return homeCheckingStatus(otherSessionLabel)
        DesktopHomeAccess.Local -> return "Подключение…"
        DesktopHomeAccess.Standard, DesktopHomeAccess.Confirmed -> Unit
    }
    return when {
        otherSessionLabel == null -> connectionStatusText(snapshot)
        otherSessionState == DesktopVpnController.State.STOPPING -> "Отключение…"
        otherSessionOperationPending -> "Подключение…"
        otherSessionState == DesktopVpnController.State.ACTIVE_UNVERIFIED -> homeCheckingStatus(otherSessionLabel)
        otherSessionState == DesktopVpnController.State.VERIFIED && otherSessionLabel == "Proxy" ->
            "Локальный SOCKS5 запущен"
        otherSessionState == DesktopVpnController.State.VERIFIED -> "Подключено"
        otherSessionState == DesktopVpnController.State.FAILED -> "Ошибка"
        else -> "Подключение…"
    }
}

private fun homeCheckingStatus(label: String?): String =
    if (label == "WARP") "Подключение к WARP…" else "Подключение…"

internal fun DesktopPowerDiscState.toSharedPowerDiscState(): PowerDiscState = when (this) {
    DesktopPowerDiscState.Off -> PowerDiscState.Off
    DesktopPowerDiscState.Connecting -> PowerDiscState.Connecting
    DesktopPowerDiscState.Connected -> PowerDiscState.Connected
}

internal fun desktopHomeStatusKey(status: String): String? = when (status) {
    "Отключено" -> "main_status_disconnected"
    "Подключение…" -> "main_status_connecting"
    "Переподключение…" -> "main_status_reconnecting"
    "Подключение к WARP…" -> "main_status_probing_warp"
    "Переключение…" -> "main_status_switching"
    "Подключено" -> "main_status_connected"
    "Отключение…" -> "main_status_disconnecting"
    "Ошибка" -> "main_status_failed"
    "Проверка подключения…" -> "desktop_status_checking"
    "Локальный режим" -> "desktop_status_local_mode"
    "Локальный SOCKS5 запущен" -> "main_proxy_endpoint_title"
    "Доступ в интернет не подтверждён" -> "desktop_status_unconfirmed"
    else -> null
}
