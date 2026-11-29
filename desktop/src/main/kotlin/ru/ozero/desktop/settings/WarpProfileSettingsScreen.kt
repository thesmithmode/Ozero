package ru.ozero.desktop.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ru.ozero.desktop.OzeroDesktopPalette
import ru.ozero.desktop.engines.warp.DesktopWarpPlatform
import ru.ozero.desktop.engines.warp.DesktopWarpRuntimeSupport
import ru.ozero.desktop.engines.warp.DesktopWarpSupport

@Composable
internal fun WarpProfileSettingsScreen(
    modifier: Modifier = Modifier,
    profiles: List<DesktopWarpProfileSlot>,
    selectedProfileId: String?,
    importError: String?,
    onImport: () -> Unit,
    onCreateCopy: () -> Unit,
    onSelect: (String) -> Unit,
    onRename: (String, String) -> Unit,
    onDelete: (String) -> Unit,
) {
    val runtimeSupport = DesktopWarpSupport.current()
    val selectedSlot = profiles.firstOrNull { it.id == selectedProfileId } ?: profiles.firstOrNull()
    var renameTarget by remember { mutableStateOf<DesktopWarpProfileSlot?>(null) }
    var renameValue by remember { mutableStateOf("") }
    var deleteTarget by remember { mutableStateOf<DesktopWarpProfileSlot?>(null) }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        WarpImportOnlyCard(runtimeSupport)
        importError?.let { WarpMessageCard(it, isError = true) }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = onCreateCopy,
                enabled = selectedSlot != null,
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(20.dp),
            ) {
                Text("Создать копию")
            }
            WarpImportButton(
                onImport = onImport,
                label = "Импорт .conf",
                modifier = Modifier.weight(1f),
            )
        }

        if (profiles.isEmpty()) {
            WarpEmptyProfileCard()
        } else {
            Text(
                text = "Профили",
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                color = OzeroDesktopPalette.Text,
            )
            profiles.forEach { slot ->
                WarpProfileSlotCard(
                    slot = slot,
                    selected = slot.id == selectedSlot?.id,
                    onSelect = { onSelect(slot.id) },
                    onRename = {
                        renameValue = slot.name
                        renameTarget = slot
                    },
                    onDelete = { deleteTarget = slot },
                )
            }
            selectedSlot?.let { WarpSelectedProfileCard(it) }
        }
    }

    renameTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { renameTarget = null },
            title = { Text("Переименовать профиль") },
            text = {
                OutlinedTextField(
                    value = renameValue,
                    onValueChange = { renameValue = it.take(64) },
                    singleLine = true,
                    label = { Text("Название") },
                )
            },
            confirmButton = {
                TextButton(
                    enabled = renameValue.isNotBlank(),
                    onClick = {
                        onRename(target.id, renameValue)
                        renameTarget = null
                    },
                ) {
                    Text("Сохранить")
                }
            },
            dismissButton = {
                TextButton(onClick = { renameTarget = null }) { Text("Отмена") }
            },
        )
    }

    deleteTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text("Удалить профиль?") },
            text = { Text("«${target.name}» будет удалён из текущего сеанса.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        onDelete(target.id)
                        deleteTarget = null
                    },
                ) {
                    Text("Удалить")
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteTarget = null }) { Text("Отмена") }
            },
        )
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
                text = "WARP-профили можно импортировать, копировать и просматривать. Desktop WARP runtime не подключён; генерация новых ключей и запуск туннеля недоступны.",
                style = MaterialTheme.typography.bodyMedium,
                color = OzeroDesktopPalette.Text2,
            )
            Text(
                text = "Профили и секреты остаются только в памяти текущего сеанса и не сохраняются на диск.",
                style = MaterialTheme.typography.bodySmall,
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
private fun WarpEmptyProfileCard() {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = OzeroDesktopPalette.GlassFill),
        border = BorderStroke(1.dp, OzeroDesktopPalette.GlassEdge),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("Конфиг не импортирован", style = MaterialTheme.typography.titleMedium)
            Text(
                text = "Импортируйте WARP .conf, чтобы добавить профиль. После этого можно выбирать, переименовывать, удалять и создавать его копии.",
                style = MaterialTheme.typography.bodySmall,
                color = OzeroDesktopPalette.Text2,
            )
        }
    }
}

@Composable
private fun WarpProfileSlotCard(
    slot: DesktopWarpProfileSlot,
    selected: Boolean,
    onSelect: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = OzeroDesktopPalette.GlassFill),
        border = BorderStroke(1.dp, OzeroDesktopPalette.GlassEdge),
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .selectable(selected = selected, onClick = onSelect, role = Role.RadioButton),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(selected = selected, onClick = null)
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = slot.name,
                        style = MaterialTheme.typography.titleSmall,
                        color = OzeroDesktopPalette.Text,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = slot.profile.config.peerEndpoint,
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        color = OzeroDesktopPalette.Text2,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                TextButton(onClick = onRename) { Text("Переименовать") }
                TextButton(onClick = onDelete) { Text("Удалить") }
            }
        }
    }
}

@Composable
private fun WarpSelectedProfileCard(slot: DesktopWarpProfileSlot) {
    val config = slot.profile.config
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
                text = slot.name,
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
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = MaterialTheme.typography.bodySmall, color = OzeroDesktopPalette.Text2)
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall.copy(
                fontFamily = if (monospace) FontFamily.Monospace else FontFamily.Default,
            ),
            color = OzeroDesktopPalette.Text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun WarpImportButton(
    onImport: () -> Unit,
    label: String,
    modifier: Modifier = Modifier,
) {
    OutlinedButton(
        onClick = onImport,
        modifier = modifier.fillMaxWidth(),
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
