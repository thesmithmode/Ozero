package ru.ozero.desktop

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import ru.ozero.desktop.engines.singbox.SingboxDesktopConnection
import ru.ozero.desktop.engines.singbox.displayAddress
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.settings.DesktopEngineChipsRow
import ru.ozero.desktop.settings.DesktopEngineOption
import ru.ozero.desktop.settings.DesktopLiveTraffic
import ru.ozero.desktop.settings.DesktopLiveTrafficCard
import ru.ozero.desktop.settings.desktopString
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.forwarder.SocksEndpoint

internal const val HOME_ERROR_SLOT_TEST_TAG = "desktop-home-error-slot"
internal const val HOME_STATUS_SUBTITLE_TEST_TAG = "desktop-home-status-subtitle"
internal const val HOME_ERROR_DETAILS_TEST_TAG = "desktop-home-error-details"
internal const val HOME_ERROR_DETAILS_MESSAGE_TEST_TAG = "desktop-home-error-details-message"

@Composable
internal fun HomePage(
    modifier: Modifier = Modifier,
    model: DesktopHomePageModel,
    actions: DesktopHomePageActions,
    homeScrollState: ScrollState = rememberScrollState(),
    errorDetailsListState: LazyListState = rememberLazyListState(),
) {
    val errorVisibility = remember { HomeErrorVisibility() }
    val onConnectAttempt = {
        errorVisibility.clear()
        actions.onConnect()
    }
    val profileError = model.profileError
    val connection = model.session.connection
    val connectionSnapshot = connection.snapshot
    val warpSnapshot = model.session.warpSnapshot
    val manualEngineId = model.controls.manualEngineId
    val engineAutoPriority = model.controls.engineAutoPriority
    val supportedEngineIds = model.controls.supportedEngineIds
    val engineIdsNeedingConfiguration = model.controls.engineIdsNeedingConfiguration
    val onManualEngineSelect = actions.onManualEngineSelect
    val otherSessionActive = model.session.otherSession.active
    val otherSessionLabel = model.session.otherSession.label
    val otherSessionState = model.session.otherSession.state
    val otherSessionOperationPending = model.session.otherSession.operationPending
    val showSwitchEngine = model.controls.showSwitchEngine
    HomeAutoConnect(model.autoConnectAtLaunch, model.controls.selectedEngineAvailable, actions)
    val idle = connectionSnapshot.state == DesktopVpnController.State.STOPPED
    val idleUnavailableReason = model.controls.unavailableReason.takeIf { idle && !otherSessionActive }
    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val fullHeight = maxHeight + desktopDockHeight + OzeroDesktopTokens.MainBottomSpacing
        val largeText = LocalDensity.current.fontScale > 1f
        val compact = maxWidth < 360.dp || fullHeight < 720.dp || largeText
        val inset = OzeroDesktopTokens.MainHorizontalPadding
        HomeLayout(
            fitPowerDisc = compact,
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(homeScrollState)
                .heightIn(min = maxHeight)
                .padding(top = if (compact) 8.dp else 0.dp),
            verticalArrangement = if (compact) {
                Arrangement.spacedBy(8.dp, Alignment.Top)
            } else {
                Arrangement.SpaceBetween
            },
        ) {
            if (!compact) {
                Spacer(Modifier.height(16.dp))
            }
            Box(Modifier.padding(horizontal = inset)) {
                HomeDesktopConnectionStatus(
                    connectionSnapshot,
                    otherSessionLabel,
                    otherSessionState,
                    otherSessionOperationPending,
                    warpSnapshot,
                    model.session.access,
                )
            }
            HomePowerControl(model, actions, compact, idle, onConnectAttempt)
            HomeConnectionControls(
                errorVisibility = errorVisibility,
                profileError = profileError ?: idleUnavailableReason,
                connectionError = connectionSnapshot.errorMessage,
                warpSnapshot = warpSnapshot,
                manualEngineId = manualEngineId,
                engineAutoPriority = engineAutoPriority,
                supportedEngineIds = supportedEngineIds,
                engineIdsNeedingConfiguration = engineIdsNeedingConfiguration,
                errorDetailsListState = errorDetailsListState,
                onManualEngineSelect = onManualEngineSelect,
                onOpenManualEngineSettings = actions.onOpenManualEngineSettings,
                onSwitchEngine = onConnectAttempt.takeIf { showSwitchEngine },
                reserveErrorSpace = !compact && idle && !otherSessionActive,
            ) {
                HomeStatusCards(model.session, compact)
            }
        }
    }
}

@Composable
private fun HomeLayout(
    fitPowerDisc: Boolean,
    modifier: Modifier,
    verticalArrangement: Arrangement.Vertical,
    content: @Composable () -> Unit,
) {
    Layout(content = content, modifier = modifier) { children, bounds ->
        val loose = bounds.copy(minWidth = 0, minHeight = 0)
        val spacing = verticalArrangement.spacing.roundToPx() * (children.size - 1)
        val items = if (fitPowerDisc) {
            val (status, power, controls) = children
            val header = status.measure(loose)
            val body = controls.measure(loose)
            val remaining = bounds.minHeight - header.height - body.height - spacing
            val size = remaining.coerceIn(112.dp.roundToPx(), 204.dp.roundToPx())
            val disc = power.measure(loose.copy(maxWidth = minOf(size, bounds.maxWidth), maxHeight = size))
            listOf(header, disc, body)
        } else {
            children.map { it.measure(loose) }
        }
        val heights = IntArray(items.size) { items[it].height }
        val height = maxOf(bounds.minHeight, heights.sum() + spacing)
        val positions = IntArray(items.size)
        with(verticalArrangement) { arrange(height, heights, positions) }
        layout(bounds.maxWidth, height) {
            items.forEachIndexed { index, item ->
                item.placeRelative((bounds.maxWidth - item.width) / 2, positions[index])
            }
        }
    }
}

@Composable
private fun HomeAutoConnect(
    autoConnectAtLaunch: Boolean,
    selectedEngineAvailable: Boolean,
    actions: DesktopHomePageActions,
) {
    val latestEngineAvailability by rememberUpdatedState(selectedEngineAvailable)
    val latestOnConnect by rememberUpdatedState(actions.onConnect)
    LaunchedEffect(autoConnectAtLaunch) {
        if (!autoConnectAtLaunch) return@LaunchedEffect
        repeat(40) {
            if (latestEngineAvailability) {
                actions.onAutoConnectHandled()
                latestOnConnect()
                return@LaunchedEffect
            }
            delay(250)
        }
        actions.onAutoConnectHandled()
        actions.onAutoConnectUnavailable()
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
    val onCancelConnect = actions.onCancelConnect
    val onDisconnect = actions.onDisconnect
    val onDisconnectOther = actions.onDisconnectOther
    val operationPending = connectionSnapshot.operationPending
    val idlePowerAvailable = !operationPending && !otherSessionOperationPending
    val selectedEngineCanStart = model.controls.selectedEngineAvailable || model.controls.selectedEngineSupported
    val powerActionCanDisconnect = !idle || otherSessionActive
    val powerDiscEnabled = showCancelConnect ||
        (idlePowerAvailable && (powerActionCanDisconnect || selectedEngineCanStart))
    val powerDiscState = if (!otherSessionActive) {
        connectionSnapshot.powerDiscState()
    } else {
        otherSessionState.toDesktopPowerDiscState(otherSessionOperationPending)
    }
    DesktopPowerDisc(
        state = model.session.access.powerState(powerDiscState),
        localOnly = model.session.access == DesktopHomeAccess.Local,
        enabled = powerDiscEnabled,
        willDisconnect = !idle || otherSessionActive,
        willCancel = showCancelConnect,
        onClick = {
            when {
                showCancelConnect -> onCancelConnect()
                otherSessionActive && idle -> onDisconnectOther()
                idle -> onConnect()
                else -> onDisconnect()
            }
        },
        diameter = if (compact) 204.dp else OzeroDesktopTokens.PowerDiscDiameter,
    )
}

@Composable
private fun HomeStatusCards(session: DesktopHomePageSession, compact: Boolean) {
    val inset = OzeroDesktopTokens.MainHorizontalPadding
    val connectionIpMetadata = session.connection.ipMetadata
    val activeProxyEndpoint = session.connection.activeProxyEndpoint
    val liveTraffic = session.liveTraffic
    if (connectionIpMetadata != null) {
        DesktopIpInfoCard(connectionIpMetadata.info, Modifier.padding(horizontal = inset))
    }
    if (activeProxyEndpoint != null) {
        DesktopProxyEndpointCard(
            activeProxyEndpoint,
            Modifier.padding(horizontal = inset),
        )
    }
    val stopped = session.connection.snapshot.state == DesktopVpnController.State.STOPPED &&
        !session.connection.snapshot.operationPending &&
        !session.otherSession.active &&
        !session.otherSession.operationPending &&
        session.otherSession.state == DesktopVpnController.State.STOPPED &&
        session.warpSnapshot.state == DesktopWarpConnection.State.STOPPED
    DesktopLiveTrafficCard(
        liveTraffic,
        Modifier.padding(horizontal = inset),
        compact = compact,
        showIdleChart = stopped,
    )
}

@Composable
private fun HomeErrorSlot(
    reserveErrorSpace: Boolean,
    visibleErrors: List<String>,
    onShowDetails: () -> Unit,
    onDismiss: (String) -> Unit,
) {
    if (reserveErrorSpace || visibleErrors.isNotEmpty()) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = OzeroDesktopTokens.MainHorizontalPadding)
                .heightIn(min = 104.dp)
                .testTag(HOME_ERROR_SLOT_TEST_TAG),
        ) {
            visibleErrors.firstOrNull()?.let { error ->
                HomeErrorCard(
                    message = error,
                    errorCount = visibleErrors.size,
                    onShowDetails = onShowDetails,
                    onDismiss = { onDismiss(error) },
                )
            }
        }
    }
}

internal class DesktopHomePageConnection(
    val snapshot: SingboxDesktopConnection.Snapshot,
    val activeProxyEndpoint: SocksEndpoint?,
    val ipMetadata: DesktopConnectionIpMetadata?,
)

internal class DesktopHomePageModel(
    val profileError: String?,
    val session: DesktopHomePageSession,
    val controls: DesktopHomePageControls,
    val autoConnectAtLaunch: Boolean,
    val showCancelConnect: Boolean,
)

internal class DesktopHomePageSession(
    val connection: DesktopHomePageConnection,
    val warpSnapshot: DesktopWarpConnection.Snapshot,
    val otherSession: DesktopHomeOtherSession,
    val liveTraffic: DesktopLiveTraffic,
    val access: DesktopHomeAccess = DesktopHomeAccess.Standard,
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
    val supportedEngineIds: Set<String>,
    val selectedEngineAvailable: Boolean,
    val selectedEngineSupported: Boolean,
    val engineIdsNeedingConfiguration: Set<String>,
    val showSwitchEngine: Boolean,
    val unavailableReason: String? = null,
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
)

@Composable
private fun DesktopIpInfoCard(info: DesktopIpInfo?, modifier: Modifier) {
    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = OzeroDesktopPalette.GlassFill),
        shape = RoundedCornerShape(20.dp),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                desktopString("ip_card_title"),
                style = MaterialTheme.typography.bodySmall,
                color = OzeroDesktopPalette.Text3,
            )
            if (info == null) {
                Text(
                    "IP не определён",
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = OzeroDesktopPalette.Text,
                )
            } else {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    info.countryCode?.let { code ->
                        Text(
                            text = desktopCountryFlag(code),
                            style = MaterialTheme.typography.titleMedium,
                        )
                    }
                    Text(
                        text = info.ip,
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = OzeroDesktopPalette.Text,
                    )
                }
            }
            // Android IpCardExitNodeValue: «город, страна» with «Страна неизвестна» when the country is missing.
            if (info != null) {
                Text(
                    listOfNotNull(
                        info.city,
                        info.country ?: desktopString("ip_card_country_unknown"),
                    ).joinToString(", "),
                    style = MaterialTheme.typography.bodySmall,
                    color = OzeroDesktopPalette.Text3,
                )
            }
        }
    }
}

private fun desktopCountryFlag(countryCode: String): String {
    if (countryCode.length != 2 || !countryCode.all { it in 'A'..'Z' }) return countryCode
    return countryCode.map { code -> String(Character.toChars(0x1F1E6 + code.code - 'A'.code)) }.joinToString("")
}

@Composable
private fun DesktopProxyEndpointCard(endpoint: SocksEndpoint, modifier: Modifier = Modifier) {
    val clipboardManager = LocalClipboardManager.current
    val address = endpoint.displayAddress()
    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = OzeroDesktopPalette.GlassFill),
        shape = RoundedCornerShape(20.dp),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = desktopString("main_proxy_endpoint_title"),
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                color = OzeroDesktopPalette.Text,
            )
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        desktopString("main_proxy_endpoint_type"),
                        style = MaterialTheme.typography.bodyMedium,
                        color = OzeroDesktopPalette.Text,
                    )
                    Text(
                        // Android's string has the loopback host built in; desktop shows the real bind host.
                        desktopString("main_proxy_endpoint_host").replace("127.0.0.1", endpoint.host),
                        style = MaterialTheme.typography.bodyMedium,
                        color = OzeroDesktopPalette.Text,
                    )
                    Text(
                        desktopString("main_proxy_endpoint_port", endpoint.port),
                        style = MaterialTheme.typography.bodyMedium,
                        color = OzeroDesktopPalette.Text,
                    )
                }
                TextButton(onClick = { clipboardManager.setText(AnnotatedString(address)) }) {
                    Text(desktopString("main_proxy_endpoint_copy"))
                }
            }
            Text(
                text = desktopString("main_proxy_endpoint_hint"),
                style = MaterialTheme.typography.bodySmall,
                color = OzeroDesktopPalette.Text3,
            )
        }
    }
}

@Composable
private fun HomeDesktopConnectionStatus(
    snapshot: SingboxDesktopConnection.Snapshot,
    otherSessionLabel: String?,
    otherSessionState: DesktopVpnController.State,
    otherSessionOperationPending: Boolean,
    warpSnapshot: DesktopWarpConnection.Snapshot,
    access: DesktopHomeAccess,
) {
    val status = homeDesktopConnectionStatus(
        snapshot,
        otherSessionLabel,
        otherSessionState,
        otherSessionOperationPending,
        access,
    )
    val singboxLabel = DesktopEngineOption.SINGBOX.name
    val engine = otherSessionLabel ?: when {
        snapshot.state == DesktopVpnController.State.ACTIVE_UNVERIFIED -> "$singboxLabel · проверка подключения…"
        snapshot.state != DesktopVpnController.State.STOPPED || snapshot.operationPending -> singboxLabel
        else -> null
    }
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        val description = when (access) {
            DesktopHomeAccess.Local -> "ByeDPI · без внешнего VPN"
            DesktopHomeAccess.Unconfirmed -> "$engine · Доступ в интернет не подтверждён"
            DesktopHomeAccess.Confirmed -> "$engine · Интернет проверен при запуске"
            else -> engine
        }
        AnimatedContent(
            targetState = status to description,
            transitionSpec = { fadeIn(tween(150)) togetherWith fadeOut(tween(150)) },
            label = "desktop-home-status",
        ) { (title, subtitle) ->
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    text = desktopHomeStatusKey(title)?.let { desktopString(it) } ?: title,
                    textAlign = TextAlign.Center,
                    style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = OzeroDesktopPalette.Text,
                )
                if (subtitle != null) {
                    Text(
                        text = subtitle,
                        modifier = Modifier.testTag(HOME_STATUS_SUBTITLE_TEST_TAG),
                        textAlign = TextAlign.Center,
                        style = MaterialTheme.typography.bodySmall,
                        color = OzeroDesktopPalette.Text3,
                    )
                }
            }
        }
        if (otherSessionLabel == "WARP" &&
            otherSessionState in setOf(
                DesktopVpnController.State.ACTIVE_UNVERIFIED,
                DesktopVpnController.State.VERIFIED,
            )
        ) {
            val warpDetail = desktopWarpHomeStatus(warpSnapshot)
            Text(
                text = warpDetail,
                modifier = Modifier.semantics { contentDescription = "Состояние WARP: $warpDetail" },
                style = MaterialTheme.typography.bodySmall,
                color = OzeroDesktopPalette.Text3,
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
    access == DesktopHomeAccess.Checking -> "Проверка подключения…"
    access == DesktopHomeAccess.Local -> "Локальный режим"
    access == DesktopHomeAccess.Unconfirmed -> "Маршрут активен"
    otherSessionLabel == null -> connectionStatusText(snapshot)
    otherSessionState == DesktopVpnController.State.STOPPING -> "Отключение…"
    otherSessionOperationPending -> "Подключение…"
    otherSessionState == DesktopVpnController.State.ACTIVE_UNVERIFIED -> "Проверка подключения…"
    otherSessionState == DesktopVpnController.State.VERIFIED -> "Подключено"
    otherSessionState == DesktopVpnController.State.FAILED -> "Ошибка"
    else -> "Подключение…"
}

internal fun desktopWarpHomeStatus(snapshot: DesktopWarpConnection.Snapshot): String {
    val profile = snapshot.activeProfileName?.takeIf(String::isNotBlank)?.let { " · $it" }.orEmpty()
    val peerStatus = if (snapshot.peerHandshakeConfirmed) "Узел отвечает" else "Ожидание ответа узла"
    val traffic = listOfNotNull(
        snapshot.receivedBytes?.takeIf { it >= 0 }?.let { "↓ ${desktopHumanReadableBytes(it)}" },
        snapshot.sentBytes?.takeIf { it >= 0 }?.let { "↑ ${desktopHumanReadableBytes(it)}" },
    ).takeIf { it.isNotEmpty() }?.joinToString(" · ")?.let { " · $it" }.orEmpty()
    return "WARP$profile · $peerStatus$traffic"
}

private fun desktopHumanReadableBytes(bytes: Long): String {
    val units = arrayOf("B", "KB", "MB", "GB", "TB")
    var value = bytes.toDouble()
    var unit = 0
    while (value >= 1024.0 && unit < units.lastIndex) {
        value /= 1024.0
        unit++
    }
    return if (unit == 0) {
        "$bytes ${units[unit]}"
    } else {
        java.lang.String.format(java.util.Locale.US, "%.1f %s", value, units[unit])
    }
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
    val transition = androidx.compose.animation.core.rememberInfiniteTransition(label = "desktop-power-disc")
    val breathScale by transition.animateFloat(
        initialValue = 1f,
        targetValue = if (state == DesktopPowerDiscState.Off) 1.06f else 1f,
        animationSpec = androidx.compose.animation.core.infiniteRepeatable(
            animation = androidx.compose.animation.core.tween(
                durationMillis = 3_600,
                easing = androidx.compose.animation.core.LinearEasing,
            ),
            repeatMode = androidx.compose.animation.core.RepeatMode.Reverse,
        ),
        label = "desktop-power-breath",
    )
    val haloPulse by transition.animateFloat(
        initialValue = 1f,
        targetValue = if (state == DesktopPowerDiscState.Connecting) 1.04f else 1f,
        animationSpec = androidx.compose.animation.core.infiniteRepeatable(
            animation = androidx.compose.animation.core.tween(
                durationMillis = 2_200,
                easing = androidx.compose.animation.core.LinearEasing,
            ),
            repeatMode = androidx.compose.animation.core.RepeatMode.Reverse,
        ),
        label = "desktop-power-halo",
    )
    val haloColor = when (state) {
        DesktopPowerDiscState.Neutral -> OzeroDesktopPalette.Violet.copy(alpha = 0.35f)
        DesktopPowerDiscState.Off -> Color.Transparent
        DesktopPowerDiscState.Connecting -> OzeroDesktopPalette.StateConnecting.copy(alpha = 0.5f)
        DesktopPowerDiscState.Connected -> OzeroDesktopPalette.StateConnected.copy(alpha = 0.55f)
    }
    val edgeColor = when (state) {
        DesktopPowerDiscState.Neutral -> OzeroDesktopPalette.Violet.copy(alpha = 0.45f)
        DesktopPowerDiscState.Off -> OzeroDesktopPalette.GlassEdge
        DesktopPowerDiscState.Connecting -> OzeroDesktopPalette.StateConnecting.copy(alpha = 0.4f)
        DesktopPowerDiscState.Connected -> OzeroDesktopPalette.StateConnected.copy(alpha = 0.45f)
    }

    BoxWithConstraints(
        modifier = Modifier.size(diameter).testTag("power_disc"),
        contentAlignment = Alignment.Center,
    ) {
        val discSize = minOf(maxWidth, maxHeight)
        val inset = ((discSize - 96.dp) / 2).coerceIn(0.dp, OzeroDesktopTokens.PowerDiscInset)
        if (state != DesktopPowerDiscState.Off) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .scale(haloPulse)
                    .clip(CircleShape)
                    .background(Brush.radialGradient(colors = listOf(haloColor, Color.Transparent))),
            )
        }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .scale(if (state == DesktopPowerDiscState.Off) breathScale else 1f)
                .padding(inset)
                .fillMaxSize()
                .clip(CircleShape)
                .background(
                    Brush.radialGradient(
                        colors = listOf(
                            Color.White.copy(alpha = 0.18f),
                            Color.White.copy(alpha = 0.04f),
                            Color.Black.copy(alpha = 0.25f),
                        ),
                        radius = discSize.value * 1.2f,
                    ),
                )
                .background(Brush.linearGradient(colors = listOf(edgeColor, Color.Transparent)))
                .clickable(enabled = enabled, onClick = onClick)
                .semantics {
                    contentDescription = when {
                        willCancel -> "Отменить подключение"
                        localOnly && willDisconnect -> "Остановить ByeDPI"
                        willDisconnect -> disconnectLabel
                        else -> connectLabel
                    }
                    role = Role.Button
                },
            contentAlignment = Alignment.Center,
        ) {
            Image(
                bitmap = OzeroDesktopLogo.bitmap,
                contentDescription = null,
                modifier = Modifier.size((discSize.value * 0.46f).toInt().dp),
                contentScale = ContentScale.Fit,
            )
        }
    }
}

private class HomeErrorVisibility {
    var suppressedEngineErrors by mutableStateOf<Pair<String?, Set<String>>?>(null)
    var dismissedErrors by mutableStateOf<Set<String>>(emptySet())

    fun clear() {
        suppressedEngineErrors = null
        dismissedErrors = emptySet()
    }
}

@Composable
private fun HomeConnectionControls(
    errorVisibility: HomeErrorVisibility,
    profileError: String?,
    connectionError: String?,
    warpSnapshot: DesktopWarpConnection.Snapshot,
    manualEngineId: String?,
    engineAutoPriority: List<String>,
    supportedEngineIds: Set<String>,
    engineIdsNeedingConfiguration: Set<String>,
    errorDetailsListState: LazyListState,
    onManualEngineSelect: (String?) -> Boolean,
    onOpenManualEngineSettings: (String) -> Unit,
    onSwitchEngine: (() -> Unit)?,
    reserveErrorSpace: Boolean,
    statusCards: @Composable () -> Unit,
) {
    val currentErrors = listOfNotNull(profileError, connectionError, warpSnapshot.errorMessage).toSet()
    val suppressedEngineErrors = errorVisibility.suppressedEngineErrors
    val dismissedErrors = errorVisibility.dismissedErrors
    LaunchedEffect(currentErrors, suppressedEngineErrors, dismissedErrors) {
        val suppressed = suppressedEngineErrors?.second.orEmpty()
        if (suppressed.isNotEmpty() && suppressed.intersect(currentErrors).isEmpty()) {
            errorVisibility.suppressedEngineErrors = null
        }
        val activeDismissedErrors = dismissedErrors.intersect(currentErrors)
        if (activeDismissedErrors != dismissedErrors) {
            errorVisibility.dismissedErrors = activeDismissedErrors
        }
    }
    val suppressedForSelection = suppressedEngineErrors
        ?.takeIf { it.first == manualEngineId }
        ?.second.orEmpty()
    val visibleErrors = currentErrors.filterNot { it in suppressedForSelection || it in dismissedErrors }
    var errorDetails by remember { mutableStateOf<List<String>?>(null) }
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        HomeErrorSlot(
            reserveErrorSpace = reserveErrorSpace,
            visibleErrors = visibleErrors,
            onShowDetails = { errorDetails = visibleErrors },
            onDismiss = { errorVisibility.dismissedErrors = dismissedErrors + it },
        )
        statusCards()
        DesktopEngineChipsRow(
            selectedEngineId = manualEngineId,
            engineOrder = engineAutoPriority,
            onSelect = { engineId ->
                if (engineId != null && engineId !in supportedEngineIds) {
                    onOpenManualEngineSettings(engineId)
                    return@DesktopEngineChipsRow
                }
                if (!onManualEngineSelect(engineId)) return@DesktopEngineChipsRow
                if (engineId != manualEngineId) {
                    errorVisibility.dismissedErrors = emptySet()
                    if (currentErrors.isNotEmpty()) {
                        errorVisibility.suppressedEngineErrors = engineId to currentErrors
                    }
                }
                if (engineId != null && engineId in engineIdsNeedingConfiguration) {
                    onOpenManualEngineSettings(engineId)
                }
            },
            modifier = Modifier.fillMaxWidth(),
        )
        if (onSwitchEngine != null) {
            OutlinedButton(
                onClick = onSwitchEngine,
                modifier = Modifier.fillMaxWidth().padding(horizontal = OzeroDesktopTokens.MainHorizontalPadding),
            ) {
                Text("Переключить движок")
            }
        }
        if (manualEngineId != null && manualEngineId in engineIdsNeedingConfiguration) {
            TextButton(onClick = { onOpenManualEngineSettings(manualEngineId) }) {
                Text("Открыть настройки движка")
            }
        }
    }
    errorDetails?.let { messages ->
        AlertDialog(
            onDismissRequest = { errorDetails = null },
            title = { Text("Сообщение об ошибке") },
            text = {
                val detailLines = messages.flatMap { it.lines() }
                LazyColumn(
                    state = errorDetailsListState,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(240.dp)
                        .testTag(HOME_ERROR_DETAILS_TEST_TAG),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(detailLines) { messageLine ->
                        Text(
                            text = messageLine,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 32.dp)
                                .testTag(HOME_ERROR_DETAILS_MESSAGE_TEST_TAG),
                            style = MaterialTheme.typography.bodyMedium,
                            color = OzeroDesktopPalette.Text2,
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { errorDetails = null }) {
                    Text("Закрыть")
                }
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun HomeErrorCard(
    message: String,
    errorCount: Int,
    onShowDetails: () -> Unit,
    onDismiss: () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth().heightIn(min = 104.dp),
        colors = CardDefaults.cardColors(containerColor = OzeroDesktopShellPalette.ShellPanel),
        shape = RoundedCornerShape(20.dp),
        border = BorderStroke(1.dp, OzeroDesktopShellPalette.ShellGlassEdge),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
        ) {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                TextButton(
                    onClick = onShowDetails,
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                ) {
                    Text(if (errorCount > 1) "Подробнее ($errorCount)" else "Подробнее")
                }
                TextButton(
                    onClick = onDismiss,
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                ) {
                    Text("Скрыть")
                }
            }
            Text(
                text = message,
                modifier = Modifier.fillMaxWidth(),
                style = MaterialTheme.typography.bodyMedium,
                color = OzeroDesktopPalette.Text2,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** Home statuses that Android shows with its own main_status_* resources; others are desktop-only. */
internal fun desktopHomeStatusKey(status: String): String? = when (status) {
    "Отключено" -> "main_status_disconnected"
    "Подключение…" -> "main_status_connecting"
    "Подключено" -> "main_status_connected"
    "Отключение…" -> "main_status_disconnecting"
    "Ошибка" -> "main_status_failed"
    else -> null
}
