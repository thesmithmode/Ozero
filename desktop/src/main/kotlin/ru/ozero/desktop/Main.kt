package ru.ozero.desktop

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState

private enum class DesktopTab(val title: String) {
    Home("Главная"),
    Servers("Серверы"),
    SplitTunnel("Разделение"),
    Settings("Настройки"),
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
    Window(
        onCloseRequest = ::exitApplication,
        title = "Ozero VPN",
        state = rememberWindowState(width = 460.dp, height = 800.dp),
    ) {
        OzeroDesktopApp()
    }
}

@Composable
private fun OzeroDesktopApp() {
    var selectedTab by remember { mutableStateOf(DesktopTab.Home) }
    var settingsDestination by remember { mutableStateOf<SettingsDestination?>(null) }
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = OzeroColors.Teal,
            secondary = OzeroColors.Aqua,
            background = OzeroColors.Bg0,
            surface = OzeroColors.Bg1,
            onSurface = OzeroColors.Text,
        ),
    ) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = OzeroColors.Bg0,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(OzeroColors.Bg1, OzeroColors.Bg0),
                        ),
                    ),
            ) {
                DesktopHeader(settingsDestination?.title ?: selectedTab.title)
                when (selectedTab) {
                    DesktopTab.Home -> HomePage(Modifier.weight(1f))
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
                color = OzeroColors.Muted,
            )
        }
        Text(
            text = "PC · PREVIEW",
            style = MaterialTheme.typography.labelSmall,
            color = OzeroColors.Aqua,
        )
    }
}

@Composable
private fun HomePage(modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            text = "VPN не подключён",
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.SemiBold,
        )
        Spacer(Modifier.height(28.dp))
        Box(
            modifier = Modifier
                .size(218.dp)
                .clip(CircleShape)
                .background(
                    Brush.radialGradient(
                        colors = listOf(OzeroColors.LakeA, OzeroColors.LakeB, OzeroColors.Bg0),
                    ),
                )
                .border(BorderStroke(1.dp, OzeroColors.GlassEdge), CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = "OZERO",
                color = OzeroColors.Text,
                fontSize = 30.sp,
                fontWeight = FontWeight.Bold,
            )
        }
        Spacer(Modifier.height(24.dp))
        Button(
            onClick = {},
            enabled = false,
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(18.dp),
        ) {
            Text("Подключение пока недоступно")
        }
        Spacer(Modifier.height(14.dp))
        InfoCard(
            message = "Это начальная настольная оболочка. Системный туннель и движки Android ещё не перенесены.",
        )
    }
}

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
        Text("Общие", color = OzeroColors.Aqua, style = MaterialTheme.typography.titleSmall)
        listOf(SettingsDestination.AutoMode, SettingsDestination.Language).forEach { destination ->
            SettingsMenuItem(destination, onNavigate)
        }
        Text("Настройки движков", color = OzeroColors.Aqua, style = MaterialTheme.typography.titleSmall)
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
        Text("Данные и диагностика", color = OzeroColors.Aqua, style = MaterialTheme.typography.titleSmall)
        listOf(
            SettingsDestination.Logs,
            SettingsDestination.TrafficStats,
            SettingsDestination.Backup,
            SettingsDestination.About,
        ).forEach { destination -> SettingsMenuItem(destination, onNavigate) }
        InfoCard("Пункты меню пока не подключены к VPN-службе. Настройки не сохраняются и движки не запускаются.")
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
        colors = ButtonDefaults.buttonColors(containerColor = OzeroColors.Panel),
    ) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(destination.title)
            Text("›", color = OzeroColors.Muted)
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
        colors = CardDefaults.cardColors(containerColor = OzeroColors.Panel),
        border = BorderStroke(1.dp, OzeroColors.GlassEdge),
    ) {
        Text(
            text = message,
            modifier = Modifier.padding(18.dp),
            style = MaterialTheme.typography.bodyMedium,
            color = OzeroColors.Muted,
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
            .padding(horizontal = 12.dp, vertical = 10.dp)
            .clip(RoundedCornerShape(28.dp))
            .background(OzeroColors.Glass)
            .border(1.dp, OzeroColors.GlassEdge, RoundedCornerShape(28.dp))
            .padding(5.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        DesktopTab.entries.forEach { tab ->
            Button(
                onClick = { onSelected(tab) },
                modifier = Modifier
                    .weight(1f)
                    .padding(2.dp),
                shape = RoundedCornerShape(20.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (selectedTab == tab) OzeroColors.SelectedTab else Color.Transparent,
                    contentColor = OzeroColors.Text,
                ),
            ) {
                Text(
                    text = tab.title,
                    maxLines = 1,
                    fontSize = 12.sp,
                )
            }
        }
    }
}

private object OzeroColors {
    val Bg0 = Color(0xFF061021)
    val Bg1 = Color(0xFF0D1C3A)
    val Panel = Color(0xFF13233F)
    val Text = Color(0xFFF4F7FB)
    val Muted = Color(0xB8F4F7FB)
    val Teal = Color(0xFF2FB4A8)
    val Aqua = Color(0xFF5AD6FF)
    val LakeA = Color(0xFF1E6F9B)
    val LakeB = Color(0xFF2D9A8A)
    val Glass = Color(0x12FFFFFF)
    val GlassEdge = Color(0x2EFFFFFF)
    val SelectedTab = Color(0x242FB4A8)
}
