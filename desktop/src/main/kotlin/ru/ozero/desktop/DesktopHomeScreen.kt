package ru.ozero.desktop

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import ru.ozero.app.ui.HomeEnginePhase
import ru.ozero.app.ui.components.ConnectionStatus
import ru.ozero.app.ui.components.CompactHomeLayout
import ru.ozero.app.ui.components.RegularHomeLayout
import ru.ozero.app.ui.components.isCompactHomeLayout
import ru.ozero.app.ui.components.ExitNodeCard
import ru.ozero.app.ui.components.ExitNodeStatus
import ru.ozero.app.ui.components.ExitNodeStatusValue
import ru.ozero.app.ui.components.PowerDiscColors
import ru.ozero.app.ui.components.PowerDiscState
import ru.ozero.app.ui.components.ProxyEndpointContent
import ru.ozero.app.ui.components.SharedPowerDisc
import ru.ozero.app.ui.resolveHomeStatusEngine
import ru.ozero.commonnet.CountryFlag
import ru.ozero.desktop.engines.singbox.SingboxDesktopConnection
import ru.ozero.desktop.engines.singbox.displayAddress
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.settings.desktopCanSelectEngine
import ru.ozero.desktop.settings.DesktopEngineChipsRow
import ru.ozero.desktop.settings.DesktopEngineScrollbar
import ru.ozero.desktop.settings.DesktopEngineOption
import ru.ozero.desktop.settings.DesktopLiveTraffic
import ru.ozero.desktop.settings.DesktopLiveTrafficCard
import ru.ozero.desktop.settings.desktopString
import ru.ozero.desktop.settings.GfVpnCyberportalConsentDialog
import ru.ozero.desktop.settings.LocalDesktopLanguageTag
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.forwarder.SocksEndpoint

internal const val HOME_STATUS_SUBTITLE_TEST_TAG = "desktop-home-status-subtitle"

@Composable
internal fun HomePage(
    modifier: Modifier = Modifier,
    model: DesktopHomePageModel,
    actions: DesktopHomePageActions,
    homeScrollState: ScrollState = LocalDesktopAppUiOverrides.current.homeScrollState ?: rememberScrollState(),
    dock: @Composable (Boolean) -> Unit = {},
) {
    val browse = actions.onBrowseGfVpn.takeIf {
        model.controls.manualEngineId == DesktopEngineOption.GFVPN.name &&
            model.powerAction() == DesktopPowerAction.START
    }
    var askCatalog by remember(browse != null) { mutableStateOf(false) }
    val russian = LocalDesktopLanguageTag.current.startsWith("ru", ignoreCase = true)
    if (browse != null && askCatalog) {
        GfVpnCyberportalConsentDialog(
            russian = russian,
            loading = false,
            onDismiss = { askCatalog = false },
            onConfirm = {
                askCatalog = false
                browse()
            },
        )
    }
    val onConnectAttempt = {
        if (browse != null) askCatalog = true else actions.onConnect()
    }
    val profileError = model.profileError
    val connection = model.session.connection
    val connectionSnapshot = connection.snapshot
    val warpSnapshot = model.session.warpSnapshot
    val engineAutoPriority = model.controls.engineAutoPriority
    val onManualEngineSelect = actions.onManualEngineSelect
    val otherSessionLabel = model.session.otherSession.label
    val otherSessionState = model.session.otherSession.state
    val otherSessionOperationPending = model.session.otherSession.operationPending
    val idle = connectionSnapshot.state == DesktopVpnController.State.STOPPED
    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val compact = isCompactHomeLayout(maxWidth, maxHeight, LocalDensity.current.fontScale)
        val inset = OzeroDesktopTokens.MainHorizontalPadding
        val engineScroll = rememberScrollState()
        val status: @Composable () -> Unit = {
            Column(Modifier.padding(horizontal = inset), horizontalAlignment = Alignment.CenterHorizontally) {
                HomeDesktopConnectionStatus(
                    connectionSnapshot,
                    otherSessionLabel,
                    otherSessionState,
                    otherSessionOperationPending,
                    model.session.access,
                    model.session.switching,
                    model.session.switchingFrom,
                    hasError = listOfNotNull(
                        profileError, connectionSnapshot.errorMessage, warpSnapshot.errorMessage,
                    ).isNotEmpty(),
                )
                model.policyGuidance?.let { guidance ->
                    val message = if (russian) {
                        guidance
                    } else {
                        "A regional Direct rule may route the check outside the tunnel. In " +
                            "${desktopString("desktop_route_title")}, add a domain rule for ipapi.co above it " +
                            "with the action ${desktopString("desktop_route_auto")}."
                    }
                    Text(message, style = MaterialTheme.typography.bodySmall)
                }
                if (model.session.access == DesktopHomeAccess.RecoveryExhausted) {
                    Text(
                        if (russian) {
                            "Не удалось подтвердить интернет после смены сети. " +
                                "Отключите VPN и подключите снова."
                        } else {
                            "Internet could not be verified after the network changed. Disconnect VPN and reconnect."
                        },
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                if (browse != null) {
                    TextButton(
                        onClick = { askCatalog = true },
                        modifier = Modifier.testTag("home-gfvpn-catalog"),
                    ) {
                        Text(if (russian) "Выбрать сервер Cyberportal" else "Choose a Cyberportal server")
                    }
                }
                if (model.showCancelConnect && model.progress != null) {
                    HomeConnectProgress(model.progress, otherSessionLabel)
                }
            }
        }
        val power: @Composable () -> Unit = {
            HomePowerControl(model, actions, compact, idle, onConnectAttempt)
        }
        val controls: @Composable () -> Unit = {
            HomeConnectionControls(
                selectedEngineId = model.controls.uiSelectedEngineId,
                engineAutoPriority = engineAutoPriority,
                onManualEngineSelect = onManualEngineSelect,
                gfVpnSupported = model.controls.gfVpnSupported,
                compact = compact,
                engineScroll = engineScroll,
                onUnavailableEngine = actions.onOpenManualEngineSettings,
            ) {
                HomeStatusCards(model.session, compact, actions.onRefreshIp)
            }
        }
        if (compact) {
            CompactHomeLayout(
                scrollState = homeScrollState,
                body = {
                    status()
                    power()
                    controls()
                },
                dock = { dock(true) },
            )
        } else {
            // Desktop may have additional progress and catalog controls; keep overflow reachable.
            Box(
                modifier = Modifier.fillMaxSize().verticalScroll(homeScrollState).heightIn(min = maxHeight),
                propagateMinConstraints = true,
            ) {
                RegularHomeLayout(
                    status = status,
                    power = power,
                    controls = { controls() },
                    dock = { dock(false) },
                    controlsDockGap = { DesktopEngineScrollbar(engineScroll, thin = true) },
                )
            }
        }
    }
}

@Composable
private fun HomeConnectProgress(progress: DesktopConnectProgress, sessionLabel: String?) {
    var prolonged by remember(progress) { mutableStateOf(false) }
    LaunchedEffect(progress) {
        delay(10_000)
        prolonged = true
    }
    val stage = desktopString(progress.phase.labelKey)
    val label = if (progress.engine == sessionLabel) stage else "${progress.engine} · $stage"
    Text(
        text = when {
            progress.cancelling -> desktopString("desktop_connect_cancelling")
            prolonged -> "$label\n${desktopString("desktop_connect_wait")}"
            else -> label
        },
        modifier = Modifier.padding(top = 4.dp).testTag("desktop-connect-progress"),
        style = MaterialTheme.typography.bodySmall,
        color = OzeroDesktopPalette.Text2,
        textAlign = TextAlign.Center,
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
private fun HomePowerControl(
    model: DesktopHomePageModel,
    actions: DesktopHomePageActions,
    compact: Boolean,
    idle: Boolean,
    onConnect: () -> Unit,
) {
    val connectionSnapshot = model.session.connection.snapshot
    val otherSessionActive = model.session.otherSession.active
    val otherSessionState = model.session.otherSession.state
    val otherSessionOperationPending = model.session.otherSession.operationPending
    val showCancelConnect = model.showCancelConnect
    val action = model.powerAction()
    val powerDiscState = if (!otherSessionActive) {
        connectionSnapshot.powerDiscState()
    } else {
        otherSessionState.toDesktopPowerDiscState(otherSessionOperationPending)
    }
    DesktopPowerDisc(
        state = model.session.access.powerState(powerDiscState),
        localOnly = model.session.access == DesktopHomeAccess.Local,
        enabled = action.enabled,
        willDisconnect = (!idle || otherSessionActive) && !model.retryableFailure(),
        willCancel = showCancelConnect,
        onClick = { action.perform(actions, onConnect) },
        diameter = if (compact) 204.dp else OzeroDesktopTokens.PowerDiscDiameter,
    )
}

@Composable
private fun HomeStatusCards(session: DesktopHomePageSession, compact: Boolean, onRefreshIp: () -> Unit) {
    val inset = OzeroDesktopTokens.MainHorizontalPadding
    val connectionIpMetadata = session.connection.ipMetadata
    val activeProxyEndpoint = session.connection.activeProxyEndpoint
    val liveTraffic = session.liveTraffic
    if (connectionIpMetadata != null) {
        val cardModifier = Modifier.padding(horizontal = inset)
        val confirmed = session.access == DesktopHomeAccess.Confirmed
        val refreshable = confirmed && connectionIpMetadata.session != null && !connectionIpMetadata.loading
        DesktopIpInfoCard(
            connectionIpMetadata,
            if (refreshable) cardModifier.clickable(onClick = onRefreshIp) else cardModifier,
        )
    }
    if (activeProxyEndpoint != null) {
        DesktopProxyEndpointCard(
            activeProxyEndpoint,
            Modifier.padding(horizontal = inset),
        )
    }
    val connection = session.connection.snapshot
    val other = session.otherSession
    val warp = session.warpSnapshot
    val connectionStopped = connection.state == DesktopVpnController.State.STOPPED && !connection.operationPending
    val otherStopped = !other.active && !other.operationPending && other.state == DesktopVpnController.State.STOPPED
    val warpStopped = warp.state == DesktopWarpConnection.State.STOPPED && !warp.operationPending
    val standard = session.access == DesktopHomeAccess.Standard && !session.switching
    val stopped = standard && connectionStopped && otherStopped && warpStopped
    DesktopLiveTrafficCard(
        liveTraffic,
        Modifier.padding(horizontal = inset),
        compact = compact,
        showIdleChart = stopped,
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
)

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
    val onBrowseGfVpn: (() -> Unit)? = null,
)

@Composable
private fun DesktopIpInfoCard(metadata: DesktopConnectionIpMetadata, modifier: Modifier) {
    ExitNodeCard(title = desktopString("ip_card_title"), modifier = modifier) {
        val info = metadata.info
        val status = when {
            metadata.loading -> ExitNodeStatus.Loading
            info == null -> ExitNodeStatus.Error(desktopString("ip_card_error", desktopString("desktop_ip_unknown")))
            else -> ExitNodeStatus.Value(
                info.ip,
                info.country,
                info.city,
                info.countryCode?.takeIf { it.length == 2 }?.let(CountryFlag::emoji),
            )
        }
        ExitNodeStatusValue(
            status = status,
            loadingText = desktopString("ip_card_loading"),
            refreshText = desktopString("ip_card_refresh"),
            unknownText = desktopString("ip_card_country_unknown"),
        )
    }
}

@Composable
private fun DesktopProxyEndpointCard(endpoint: SocksEndpoint, modifier: Modifier = Modifier) {
    val clipboardManager = LocalClipboardManager.current
    ProxyEndpointContent(
        title = desktopString("desktop_tun_internal"),
        type = desktopString("main_proxy_endpoint_type"),
        host = desktopString("main_proxy_endpoint_host").replace("127.0.0.1", endpoint.host),
        port = desktopString("main_proxy_endpoint_port", endpoint.port),
        copyLabel = desktopString("main_proxy_endpoint_copy"),
        hint = desktopString("desktop_tun_endpoint_hint"),
        onCopy = { clipboardManager.setText(AnnotatedString(endpoint.displayAddress())) },
        modifier = modifier,
        containerColor = OzeroDesktopPalette.GlassFill,
        textColor = OzeroDesktopPalette.Text,
        hintColor = OzeroDesktopPalette.Text3,
    )
}

@Composable
private fun HomeDesktopConnectionStatus(
    snapshot: SingboxDesktopConnection.Snapshot,
    otherSessionLabel: String?,
    otherSessionState: DesktopVpnController.State,
    otherSessionOperationPending: Boolean,
    access: DesktopHomeAccess,
    switching: Boolean,
    switchingFrom: String?,
    hasError: Boolean,
) {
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
    val state = if (otherSessionLabel != null) otherSessionState else snapshot.state
    val pending = if (otherSessionLabel != null) otherSessionOperationPending else snapshot.operationPending
    val phase = when {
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
    val subtitle = if (access == DesktopHomeAccess.Local && !switching) {
        "ByeDPI"
    } else {
        resolveHomeStatusEngine(phase, engine, switching, switchingFrom)
    }
    AnimatedContent(
        targetState = status to subtitle,
        transitionSpec = { fadeIn(tween(150)) togetherWith fadeOut(tween(150)) },
        label = "desktop-home-status",
    ) { (title, description) ->
        val semantics = if ((title to description) == (status to subtitle)) {
            Modifier
        } else {
            Modifier.clearAndSetSemantics {}
        }
        Box(semantics) {
            ConnectionStatus(
                title = desktopHomeStatusKey(title)?.let { desktopString(it) } ?: title,
                subtitle = description,
                subtitleModifier = Modifier.testTag(HOME_STATUS_SUBTITLE_TEST_TAG),
            )
        }
    }
}

private fun homeDesktopConnectionStatus(
    snapshot: SingboxDesktopConnection.Snapshot,
    otherSessionLabel: String?,
    otherSessionState: DesktopVpnController.State,
    otherSessionOperationPending: Boolean,
    access: DesktopHomeAccess,
): String = when {
    access == DesktopHomeAccess.Failed -> "Ошибка"
    access == DesktopHomeAccess.Recovering -> "Восстановление: проверка сети…"
    access == DesktopHomeAccess.Checking -> "Проверка подключения…"
    access == DesktopHomeAccess.Local -> "Локальный режим"
    access == DesktopHomeAccess.Unconfirmed || access == DesktopHomeAccess.RecoveryExhausted ->
        "Доступ в интернет не подтверждён"
    otherSessionLabel == null -> connectionStatusText(snapshot)
    otherSessionState == DesktopVpnController.State.STOPPING -> "Отключение…"
    otherSessionOperationPending -> "Подключение…"
    otherSessionState == DesktopVpnController.State.ACTIVE_UNVERIFIED -> "Проверка подключения…"
    otherSessionState == DesktopVpnController.State.VERIFIED -> "Подключено"
    otherSessionState == DesktopVpnController.State.FAILED -> "Ошибка"
    else -> "Подключение…"
}

@Composable
private fun DesktopPowerDisc(
    state: DesktopPowerDiscState,
    enabled: Boolean,
    localOnly: Boolean,
    willDisconnect: Boolean,
    willCancel: Boolean,
    onClick: () -> Unit,
    diameter: androidx.compose.ui.unit.Dp,
) {
    val connectLabel = desktopString("a11y_connect_button")
    val disconnectLabel = desktopString("a11y_disconnect_button")
    BoxWithConstraints(
        modifier = Modifier.size(diameter).testTag("power_disc"),
        contentAlignment = Alignment.Center,
    ) {
        val discSize = minOf(maxWidth, maxHeight)
        val inset = ((discSize - 96.dp) / 2).coerceIn(0.dp, OzeroDesktopTokens.PowerDiscInset)
        SharedPowerDisc(
            state = state.toSharedPowerDiscState(),
            diameter = discSize,
            inset = inset,
            animateIdle = false,
            animateHalo = false,
            neutral = state == DesktopPowerDiscState.Neutral,
            colors = PowerDiscColors(
                connecting = OzeroDesktopPalette.StateConnecting,
                connected = OzeroDesktopPalette.StateConnected,
                amber = OzeroDesktopPalette.Amber,
                violet = OzeroDesktopPalette.Violet,
                glassEdge = OzeroDesktopPalette.GlassEdge,
            ),
            buttonModifier = Modifier,
            enabled = enabled,
            onClick = onClick,
            contentDescription = when {
                willCancel -> desktopString("desktop_cancel_connect")
                localOnly && willDisconnect -> desktopString("desktop_stop_byedpi")
                willDisconnect -> disconnectLabel
                else -> connectLabel
            },
        ) { logoModifier ->
            Image(
                bitmap = OzeroDesktopLogo.bitmap,
                contentDescription = null,
                modifier = logoModifier,
                contentScale = ContentScale.Fit,
            )
        }
    }
}

internal fun DesktopPowerDiscState.toSharedPowerDiscState(): PowerDiscState = when (this) {
    DesktopPowerDiscState.Off -> PowerDiscState.Off
    DesktopPowerDiscState.Connecting -> PowerDiscState.Connecting
    DesktopPowerDiscState.Connected, DesktopPowerDiscState.Neutral -> PowerDiscState.Connected
}

@Composable
private fun HomeConnectionControls(
    selectedEngineId: String?,
    engineAutoPriority: List<String>,
    onManualEngineSelect: (String?) -> Boolean,
    onUnavailableEngine: (String) -> Unit,
    gfVpnSupported: Boolean,
    compact: Boolean,
    engineScroll: ScrollState,
    statusCards: @Composable () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        statusCards()
        DesktopEngineChipsRow(
            selectedEngineId = selectedEngineId,
            engineOrder = engineAutoPriority,
            onSelect = { engineId ->
                if (engineId != null && !desktopCanSelectEngine(engineId, gfVpnSupported)) {
                    onUnavailableEngine(engineId)
                } else {
                    onManualEngineSelect(engineId)
                }
            },
            modifier = Modifier.fillMaxWidth(),
            scrollState = engineScroll,
            showScrollbar = compact,
        )
    }
}

internal fun desktopHomeStatusKey(status: String): String? = when (status) {
    "Отключено" -> "main_status_disconnected"
    "Подключение…" -> "main_status_connecting"
    "Восстановление: проверка сети…" -> "desktop_status_network_recheck"
    "Переключение…" -> "main_status_switching"
    "Подключено" -> "main_status_connected"
    "Отключение…" -> "main_status_disconnecting"
    "Ошибка" -> "main_status_failed"
    "Проверка подключения…" -> "desktop_status_checking"
    "Локальный режим" -> "desktop_status_local_mode"
    "Доступ в интернет не подтверждён" -> "desktop_status_unconfirmed"
    else -> null
}
