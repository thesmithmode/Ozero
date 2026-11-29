package ru.ozero.desktop.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import ru.ozero.desktop.OzeroDesktopPalette
import ru.ozero.desktop.engines.warp.DesktopWarpPlatform
import ru.ozero.desktop.engines.warp.DesktopWarpProfile
import ru.ozero.desktop.engines.warp.DesktopWarpRuntimeSupport
import ru.ozero.desktop.engines.warp.DesktopWarpSupport

@Composable
internal fun WarpProfileSettingsScreen(
    modifier: Modifier = Modifier,
    profile: DesktopWarpProfile?,
    importError: String?,
    onImport: () -> Unit,
) {
    val runtimeSupport = DesktopWarpSupport.current()

    Column(
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        WarpImportOnlyCard(runtimeSupport)
        importError?.let { WarpMessageCard(it, isError = true) }
        if (profile == null) {
            WarpEmptyProfileCard(onImport = onImport)
        } else {
            WarpImportedProfileCard(profile = profile, onImport = onImport)
        }
    }
}

@Composable
private fun WarpImportOnlyCard(runtimeSupport: DesktopWarpRuntimeSupport) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = OzeroDesktopPalette.GlassFill),
        border = BorderStroke(1.dp, OzeroDesktopPalette.GlassEdge),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "Только импорт",
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                color = OzeroDesktopPalette.Aqua,
            )
            Text(
                text = "WARP-профиль можно импортировать и просмотреть. Desktop WARP runtime не подключён; эта страница не запускает туннель.",
                style = MaterialTheme.typography.bodyMedium,
                color = OzeroDesktopPalette.Text2,
            )
            Text(
                text = "Платформа: ${runtimeSupport.platformLabel()}",
                style = MaterialTheme.typography.bodySmall,
                color = OzeroDesktopPalette.Text3,
            )
            Text(
                text = "Что потребуется для подключения:",
                style = MaterialTheme.typography.labelMedium,
                color = OzeroDesktopPalette.Text,
            )
            runtimeSupport.missingRequirements.forEach { requirement ->
                Text(
                    text = "• $requirement",
                    style = MaterialTheme.typography.bodySmall,
                    color = OzeroDesktopPalette.Text2,
                )
            }
        }
    }
}

@Composable
private fun WarpEmptyProfileCard(onImport: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = OzeroDesktopPalette.GlassFill),
        border = BorderStroke(1.dp, OzeroDesktopPalette.GlassEdge),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("Конфиг не импортирован", style = MaterialTheme.typography.titleMedium)
            Text(
                text = "Импортируйте WARP .conf для просмотра. Ключи и лицензия не будут показаны целиком или сохранены.",
                style = MaterialTheme.typography.bodySmall,
                color = OzeroDesktopPalette.Text2,
            )
            WarpImportButton(onImport = onImport, label = "Импорт из файла .conf")
        }
    }
}

@Composable
private fun WarpImportedProfileCard(
    profile: DesktopWarpProfile,
    onImport: () -> Unit,
) {
    val config = profile.config
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = OzeroDesktopPalette.GlassFill),
        border = BorderStroke(1.dp, OzeroDesktopPalette.GlassEdge),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "Импортированный WARP-профиль",
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
            )
            WarpField("PrivateKey", maskSecret(config.privateKey))
            WarpField("Account license", maskSecret(config.accountLicense))
            WarpField("Endpoint", config.peerEndpoint, monospace = true)
            WarpField("Address (IPv4)", config.interfaceAddressV4, monospace = true)
            if (config.interfaceAddressV6.isNotBlank()) {
                WarpField("Address (IPv6)", config.interfaceAddressV6, monospace = true)
            }
            WarpField("DNS", config.dnsServers.joinToString(", "))
            WarpField("MTU", config.mtu.toString())
            WarpField("PersistentKeepalive", "${config.keepaliveSeconds}s")
            Text(
                text = "Профиль хранится только в памяти текущего сеанса. Подключение из desktop пока недоступно.",
                style = MaterialTheme.typography.bodySmall,
                color = OzeroDesktopPalette.Text2,
            )
            WarpImportButton(onImport = onImport, label = "Выбрать другой .conf")
        }
    }
}

@Composable
private fun WarpField(
    label: String,
    value: String,
    monospace: Boolean = false,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(label, style = MaterialTheme.typography.bodySmall, color = OzeroDesktopPalette.Text2)
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall.copy(
                fontFamily = if (monospace) FontFamily.Monospace else FontFamily.Default,
            ),
            color = OzeroDesktopPalette.Text,
        )
    }
}

@Composable
private fun WarpImportButton(onImport: () -> Unit, label: String) {
    OutlinedButton(
        onClick = onImport,
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = ButtonDefaults.outlinedButtonColors(contentColor = OzeroDesktopPalette.Text),
        border = BorderStroke(1.dp, OzeroDesktopPalette.GlassEdge),
    ) {
        Text(label)
    }
}

@Composable
private fun WarpMessageCard(message: String, isError: Boolean = false) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = OzeroDesktopPalette.GlassFill),
        border = BorderStroke(1.dp, OzeroDesktopPalette.GlassEdge),
    ) {
        Text(
            text = message,
            modifier = Modifier.padding(16.dp),
            style = MaterialTheme.typography.bodySmall,
            color = if (isError) MaterialTheme.colorScheme.error else OzeroDesktopPalette.Text2,
        )
    }
}

private fun DesktopWarpRuntimeSupport.platformLabel(): String = when (platform) {
    DesktopWarpPlatform.LINUX_X64 -> "Linux x64"
    DesktopWarpPlatform.WINDOWS_X64 -> "Windows x64"
    DesktopWarpPlatform.UNSUPPORTED -> "неподдерживаемая платформа"
}

private fun maskSecret(value: String): String = if (value.isBlank()) "—" else "••••••••"
