package ru.ozero.desktop

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import java.awt.FileDialog
import java.awt.Frame
import java.io.File
import java.io.FilenameFilter
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import ru.ozero.desktop.engines.singbox.SingboxDesktopConnection
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.vpn.core.DesktopVpnController

private enum class DesktopTab(
    val title: String,
    val icon: OzeroDesktopNavigationIcon,
    val screenTitle: String,
) {
    Home("Главная", OzeroDesktopNavigationIcon.Home, "Главная"),
    Servers("Параметры", OzeroDesktopNavigationIcon.Servers, "Серверы"),
    SplitTunnel("Туннелирование", OzeroDesktopNavigationIcon.SplitTunnel, "Разделение"),
    Settings("Настройки", OzeroDesktopNavigationIcon.Settings, "Настройки"),
}

private enum class SettingsDestination(val title: String) {
    AutoMode("Автоматический режим"),
    Language("Язык"),
    ByeDpi("ByeDPI"),
    Fptn("FPTN"),
    GfVpn("gfVPN"),
    Masque("MASQUE"),
    MasterDns("MasterDNS"),
    Opera("Opera"),
    TelegramWss("Telegram WSS"),
    Urnetwork("URnetwork"),
    Warp("WARP"),
    Singbox("sing-box"),
    Logs("Журнал"),
    TrafficStats("Статистика трафика"),
    Backup("Резервная копия"),
    About("О приложении"),
}

fun main() = application {
    val connection = remember { SingboxDesktopConnection() }
    Window(
        onCloseRequest = {
            if (connection.stopAndClose()) exitApplication()
        },
        title = "Ozero VPN",
        state = rememberWindowState(width = 460.dp, height = 800.dp),
    ) {
        OzeroDesktopApp(connection)
    }
}

@Composable
private fun OzeroDesktopApp(connection: SingboxDesktopConnection) {
    var selectedTab by remember { mutableStateOf(DesktopTab.Home) }
    var settingsDestination by remember { mutableStateOf<SettingsDestination?>(null) }
    var profile by remember { mutableStateOf<SingboxDesktopProfile?>(null) }
    var profileError by remember { mutableStateOf<String?>(null) }
    var connectionSnapshot by remember { mutableStateOf(connection.snapshot()) }

    LaunchedEffect(connection) {
        while (isActive) {
            connectionSnapshot = connection.snapshot()
            delay(CONNECTION_STATE_POLL_MS)
        }
    }

    OzeroDesktopTheme {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = OzeroDesktopPalette.Bg0,
        ) {
            Box(modifier = Modifier.fillMaxSize()) {
                if (selectedTab == DesktopTab.Home) {
                    OzeroDesktopBackground(
                        state = connectionSnapshot.backdropState(),
                        content = {},
                    )
                } else {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(
                                Brush.verticalGradient(
                                    colors = listOf(OzeroDesktopPalette.Bg1, OzeroDesktopPalette.Bg0),
                                ),
                            ),
                    )
                }
                Column(modifier = Modifier.fillMaxSize()) {
                    if (selectedTab != DesktopTab.Home) {
                        DesktopHeader(settingsDestination?.title ?: selectedTab.screenTitle)
                    }
                    when (selectedTab) {
                        DesktopTab.Home -> HomePage(
                            modifier = Modifier.weight(1f),
                            profileLoaded = profile != null,
                            profileError = profileError,
                            connectionSnapshot = connectionSnapshot,
                            onImport = {
                                val selectedFile = chooseSingboxProfileFile()
                                if (selectedFile != null) {
                                    profile = null
                                    profileError = null
                                    try {
                                        profile = SingboxDesktopProfile.read(selectedFile.toPath())
                                    } catch (failure: IllegalArgumentException) {
                                        profileError = failure.message ?: "Профиль sing-box не поддерживается."
                                    } catch (_: Exception) {
                                        profileError = "Не удалось прочитать JSON-файл профиля."
                                    }
                                }
                            },
                            onConnect = { profile?.let(connection::connect) },
                            onDisconnect = connection::disconnect,
                        )
                        DesktopTab.Servers -> PlaceholderPage(
                            title = "Серверы",
                            message = "Каталог серверов пока не подключён.",
                            modifier = Modifier.weight(1f),
                        )
                        DesktopTab.SplitTunnel -> PlaceholderPage(
                            title = "Разделение трафика",
                            message = "Выбор приложений и маршрутизация пока не поддерживаются на ПК.",
                            modifier = Modifier.weight(1f),
                        )
                        DesktopTab.Settings -> if (settingsDestination == null) {
                            SettingsPage(
                                modifier = Modifier.weight(1f),
                                onNavigate = { settingsDestination = it },
                            )
                        } else {
                            SettingsDestinationPage(
                                destination = requireNotNull(settingsDestination),
                                modifier = Modifier.weight(1f),
                                onBack = { settingsDestination = null },
                            )
                        }
                    }
                    DesktopDock(
                        selectedTab = selectedTab,
                        onSelected = {
                            selectedTab = it
                            settingsDestination = null
                        },
                    )
                    Spacer(modifier = Modifier.height(OzeroDesktopTokens.MainBottomSpacing))
                }
            }
        }
    }
}

@Composable
private fun DesktopHeader(title: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 16.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column {
            Text(
                text = "Ozero",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
            )
            Text(
                text = title,
                style = MaterialTheme.typography.bodySmall,
                color = OzeroDesktopPalette.Text2,
            )
        }
        Text(
            text = "PC · PREVIEW",
            style = MaterialTheme.typography.labelSmall,
            color = OzeroDesktopPalette.Aqua,
        )
    }
}

@Composable
private fun HomePage(
    modifier: Modifier = Modifier,
    profileLoaded: Boolean,
    profileError: String?,
    connectionSnapshot: SingboxDesktopConnection.Snapshot,
    onImport: () -> Unit,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
) {
    val idle = connectionSnapshot.state == DesktopVpnController.State.STOPPED
    val operationPending = connectionSnapshot.operationPending
    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val compact = maxWidth < 360.dp || maxHeight < 720.dp || LocalDensity.current.fontScale > 1f
        val powerDiscEnabled = !operationPending && (profileLoaded || !idle)
        if (compact) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = OzeroDesktopTokens.MainHorizontalPadding, vertical = 8.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                DesktopConnectionStatus(connectionSnapshot)
                DesktopPowerDisc(
                    state = connectionSnapshot.powerDiscState(),
                    enabled = powerDiscEnabled,
                    willDisconnect = !idle,
                    onClick = { if (idle) onConnect() else onDisconnect() },
                    diameter = 204.dp,
                )
                HomeConnectionControls(
                    profileLoaded = profileLoaded,
                    profileError = profileError,
                    connectionError = connectionSnapshot.errorMessage,
                    importEnabled = idle && !operationPending,
                    onImport = onImport,
                )
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = OzeroDesktopTokens.MainHorizontalPadding),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Spacer(Modifier.height(OzeroDesktopTokens.MainTopSpacing))
                DesktopConnectionStatus(connectionSnapshot)
                Box(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    contentAlignment = Alignment.Center,
                ) {
                    DesktopPowerDisc(
                        state = connectionSnapshot.powerDiscState(),
                        enabled = powerDiscEnabled,
                        willDisconnect = !idle,
                        onClick = { if (idle) onConnect() else onDisconnect() },
                        diameter = OzeroDesktopTokens.PowerDiscDiameter,
                    )
                }
                HomeConnectionControls(
                    profileLoaded = profileLoaded,
                    profileError = profileError,
                    connectionError = connectionSnapshot.errorMessage,
                    importEnabled = idle && !operationPending,
                    onImport = onImport,
                )
            }
        }
    }
}

@Composable
private fun DesktopConnectionStatus(snapshot: SingboxDesktopConnection.Snapshot) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text = connectionStatusText(snapshot),
            style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.SemiBold),
            color = if (snapshot.state == DesktopVpnController.State.FAILED) {
                OzeroDesktopPalette.StateDanger
            } else {
                OzeroDesktopPalette.Text
            },
        )
        if (snapshot.state != DesktopVpnController.State.STOPPED || snapshot.operationPending) {
            Text(
                text = if (snapshot.state == DesktopVpnController.State.ACTIVE_UNVERIFIED) {
                    "sing-box · трафик не проверен"
                } else {
                    "sing-box"
                },
                style = MaterialTheme.typography.bodySmall,
                color = OzeroDesktopPalette.Text3,
            )
        }
    }
}

@Composable
private fun DesktopPowerDisc(
    state: DesktopPowerDiscState,
    enabled: Boolean,
    willDisconnect: Boolean,
    onClick: () -> Unit,
    diameter: androidx.compose.ui.unit.Dp,
) {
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
        DesktopPowerDiscState.Off -> Color.Transparent
        DesktopPowerDiscState.Connecting -> OzeroDesktopPalette.StateConnecting.copy(alpha = 0.5f)
        DesktopPowerDiscState.Connected -> OzeroDesktopPalette.StateConnected.copy(alpha = 0.55f)
    }
    val edgeColor = when (state) {
        DesktopPowerDiscState.Off -> OzeroDesktopPalette.GlassEdge
        DesktopPowerDiscState.Connecting -> OzeroDesktopPalette.StateConnecting.copy(alpha = 0.4f)
        DesktopPowerDiscState.Connected -> OzeroDesktopPalette.StateConnected.copy(alpha = 0.45f)
    }

    Box(
        modifier = Modifier.size(diameter),
        contentAlignment = Alignment.Center,
    ) {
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
                .padding(OzeroDesktopTokens.PowerDiscInset)
                .fillMaxSize()
                .clip(CircleShape)
                .background(
                    Brush.radialGradient(
                        colors = listOf(
                            Color.White.copy(alpha = 0.18f),
                            Color.White.copy(alpha = 0.04f),
                            Color.Black.copy(alpha = 0.25f),
                        ),
                        radius = diameter.value * 1.2f,
                    ),
                )
                .background(Brush.linearGradient(colors = listOf(edgeColor, Color.Transparent)))
                .clickable(enabled = enabled, onClick = onClick)
                .semantics {
                    contentDescription = if (willDisconnect) "Отключить VPN" else "Подключить VPN"
                    role = Role.Button
                },
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = "OZERO",
                color = OzeroDesktopPalette.Text,
                fontSize = 30.sp,
                fontWeight = FontWeight.Bold,
            )
        }
    }
}

@Composable
private fun HomeConnectionControls(
    profileLoaded: Boolean,
    profileError: String?,
    connectionError: String?,
    importEnabled: Boolean,
    onImport: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        OutlinedButton(
            onClick = onImport,
            enabled = importEnabled,
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(20.dp),
            colors = ButtonDefaults.outlinedButtonColors(contentColor = OzeroDesktopPalette.Text),
            border = BorderStroke(1.dp, OzeroDesktopPalette.GlassEdge),
        ) {
            Text(if (profileLoaded) "Выбрать другой JSON-профиль" else "Импортировать JSON-профиль")
        }
        Text(
            text = if (profileLoaded) {
                "Профиль sing-box загружен и хранится только в памяти."
            } else {
                "Выберите sing-box JSON с SOCKS-входом на 127.0.0.1."
            },
            style = MaterialTheme.typography.bodySmall,
            color = OzeroDesktopPalette.Text2,
        )
        profileError?.let { InfoCard(it) }
        connectionError?.let { InfoCard(it) }
    }
}

private enum class DesktopPowerDiscState { Off, Connecting, Connected }

private fun SingboxDesktopConnection.Snapshot.powerDiscState(): DesktopPowerDiscState = when {
    state == DesktopVpnController.State.ACTIVE_UNVERIFIED -> DesktopPowerDiscState.Connected
    state == DesktopVpnController.State.STARTING || disconnecting || state == DesktopVpnController.State.STOPPING ->
        DesktopPowerDiscState.Connecting
    else -> DesktopPowerDiscState.Off
}

private fun SingboxDesktopConnection.Snapshot.backdropState(): OzeroDesktopBackdropState = when (powerDiscState()) {
    DesktopPowerDiscState.Off -> OzeroDesktopBackdropState.Off
    DesktopPowerDiscState.Connecting -> OzeroDesktopBackdropState.Connecting
    DesktopPowerDiscState.Connected -> OzeroDesktopBackdropState.Connected
}

private fun chooseSingboxProfileFile(): File? {
    val dialog = FileDialog(null as Frame?, "Импорт профиля sing-box", FileDialog.LOAD).apply {
        filenameFilter = FilenameFilter { _, name -> name.endsWith(".json", ignoreCase = true) }
    }
    dialog.isVisible = true
    val selected = dialog.file ?: return null
    val directory = dialog.directory ?: return null
    return File(directory, selected)
}

private fun connectionStatusText(snapshot: SingboxDesktopConnection.Snapshot): String = when {
    snapshot.disconnecting -> "Отключение…"
    snapshot.operationPending -> "Подключение…"
    snapshot.state == DesktopVpnController.State.STOPPED -> "Отключено"
    snapshot.state == DesktopVpnController.State.STARTING -> "Подключение…"
    snapshot.state == DesktopVpnController.State.ACTIVE_UNVERIFIED -> "Подключено"
    snapshot.state == DesktopVpnController.State.STOPPING -> "Отключение…"
    snapshot.state == DesktopVpnController.State.FAILED -> "Ошибка"
    else -> "Отключено"
}

private const val CONNECTION_STATE_POLL_MS = 250L

@Composable
private fun SettingsPage(
    modifier: Modifier = Modifier,
    onNavigate: (SettingsDestination) -> Unit,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text("Настройки", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
        Text("Общие", color = OzeroDesktopPalette.Aqua, style = MaterialTheme.typography.titleSmall)
        listOf(SettingsDestination.AutoMode, SettingsDestination.Language).forEach { destination ->
            SettingsMenuItem(destination, onNavigate)
        }
        Text("Настройки движков", color = OzeroDesktopPalette.Aqua, style = MaterialTheme.typography.titleSmall)
        listOf(
            SettingsDestination.ByeDpi,
            SettingsDestination.Fptn,
            SettingsDestination.GfVpn,
            SettingsDestination.Masque,
            SettingsDestination.MasterDns,
            SettingsDestination.Opera,
            SettingsDestination.TelegramWss,
            SettingsDestination.Urnetwork,
            SettingsDestination.Warp,
            SettingsDestination.Singbox,
        ).forEach { destination -> SettingsMenuItem(destination, onNavigate) }
        Text("Данные и диагностика", color = OzeroDesktopPalette.Aqua, style = MaterialTheme.typography.titleSmall)
        listOf(
            SettingsDestination.Logs,
            SettingsDestination.TrafficStats,
            SettingsDestination.Backup,
            SettingsDestination.About,
        ).forEach { destination -> SettingsMenuItem(destination, onNavigate) }
        InfoCard("Остальные настройки пока не подключены. Импортируйте sing-box JSON на главном экране, чтобы подключиться.")
    }
}

@Composable
private fun SettingsMenuItem(
    destination: SettingsDestination,
    onNavigate: (SettingsDestination) -> Unit,
) {
    Button(
        onClick = { onNavigate(destination) },
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        colors = ButtonDefaults.buttonColors(containerColor = OzeroDesktopShellPalette.Panel),
    ) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(destination.title)
            Text("›", color = OzeroDesktopPalette.Text2)
        }
    }
}

@Composable
private fun SettingsDestinationPage(
    destination: SettingsDestination,
    modifier: Modifier = Modifier,
    onBack: () -> Unit,
) {
    Column(
        modifier = modifier.fillMaxWidth().padding(horizontal = 20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Button(onClick = onBack) { Text("‹  Настройки") }
        Text(destination.title, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
        InfoCard("Экран найден в структуре Android-приложения, но его логика и системные действия ещё не перенесены в ПК-версию.")
    }
}

@Composable
private fun PlaceholderPage(
    title: String,
    message: String,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.SemiBold,
        )
        Spacer(Modifier.height(16.dp))
        InfoCard(message)
    }
}

@Composable
private fun InfoCard(message: String) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = OzeroDesktopShellPalette.Panel),
        border = BorderStroke(1.dp, OzeroDesktopShellPalette.GlassEdge),
    ) {
        Text(
            text = message,
            modifier = Modifier.padding(18.dp),
            style = MaterialTheme.typography.bodyMedium,
            color = OzeroDesktopPalette.Text2,
        )
    }
}

@Composable
private fun DesktopDock(
    selectedTab: DesktopTab,
    onSelected: (DesktopTab) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = OzeroDesktopTokens.MainHorizontalPadding)
            .clip(RoundedCornerShape(OzeroDesktopTokens.DockRadius))
            .background(
                Brush.linearGradient(
                    colors = listOf(Color.White.copy(alpha = 0.06f), Color.White.copy(alpha = 0.03f)),
                ),
            )
            .border(
                0.5.dp,
                OzeroDesktopPalette.GlassEdge,
                RoundedCornerShape(OzeroDesktopTokens.DockRadius),
            )
            .padding(
                horizontal = OzeroDesktopTokens.DockHorizontalPadding,
                vertical = OzeroDesktopTokens.DockVerticalPadding,
            ),
        horizontalArrangement = Arrangement.spacedBy(OzeroDesktopTokens.DockGap),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        DesktopTab.entries.forEach { tab ->
            val isSelected = selectedTab == tab
            val tint = if (isSelected) OzeroDesktopPalette.Text else OzeroDesktopPalette.Text2
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(OzeroDesktopTokens.DockButtonRadius))
                    .background(if (isSelected) Color.White.copy(alpha = 0.10f) else Color.Transparent)
                    .clickable { onSelected(tab) }
                    .semantics {
                        role = Role.Tab
                        selected = isSelected
                    }
                    .padding(vertical = OzeroDesktopTokens.DockButtonVerticalPadding, horizontal = 4.dp),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    OzeroDesktopNavigationIcon(
                        icon = tab.icon,
                        tint = tint,
                        modifier = Modifier.size(OzeroDesktopTokens.DockIconSize),
                    )
                    Text(
                        text = tab.title,
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 10.5.sp,
                            lineHeight = 16.sp,
                        ),
                        color = tint,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}
