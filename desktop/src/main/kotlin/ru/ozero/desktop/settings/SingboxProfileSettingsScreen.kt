package ru.ozero.desktop.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import ru.ozero.desktop.OzeroDesktopPalette
import ru.ozero.desktop.engines.singbox.SingboxDesktopConnection
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.vpn.core.DesktopVpnController

@Composable
internal fun SingboxProfileSettingsScreen(
    modifier: Modifier = Modifier,
    profile: SingboxDesktopProfile?,
    profileId: String?,
    savedProfileId: String?,
    importError: String?,
    preferencesError: String?,
    connectionSnapshot: SingboxDesktopConnection.Snapshot,
    onImport: () -> Unit,
    onSaveSelection: () -> Unit,
) {
    val canImport = connectionSnapshot.state == DesktopVpnController.State.STOPPED &&
        !connectionSnapshot.operationPending && !connectionSnapshot.disconnecting

    Column(
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = "sing-box",
            style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.SemiBold),
        )
        Text(
            text = "Импортируйте JSON-профиль. Исходный JSON и секреты остаются в памяти и не сохраняются.",
            style = MaterialTheme.typography.bodyMedium,
            color = OzeroDesktopPalette.Text2,
        )
        OutlinedButton(
            onClick = onImport,
            enabled = canImport,
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(20.dp),
            colors = ButtonDefaults.outlinedButtonColors(contentColor = OzeroDesktopPalette.Text),
            border = BorderStroke(1.dp, OzeroDesktopPalette.GlassEdge),
        ) {
            Text(if (profile == null) "Импортировать JSON-профиль" else "Выбрать другой JSON-профиль")
        }

        importError?.let { ProfileMessageCard(it) }
        preferencesError?.let { ProfileMessageCard(it) }

        if (profile != null && profileId != null) {
            SingboxProfileSummary(
                profile = profile,
                selectionSaved = savedProfileId == profileId,
                onSaveSelection = onSaveSelection,
            )
        } else if (savedProfileId != null) {
            ProfileMessageCard(
                "Ранее выбран профиль sing-box. Для подключения импортируйте JSON снова: профиль с секретами не хранится в настройках.",
            )
        } else {
            ProfileMessageCard("Поддерживается sing-box с локальным SOCKS-входом на 127.0.0.1.")
        }
    }
}

@Composable
private fun SingboxProfileSummary(
    profile: SingboxDesktopProfile,
    selectionSaved: Boolean,
    onSaveSelection: () -> Unit,
) {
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
                text = "Импортированный профиль",
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
            )
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("Локальный SOCKS")
                Text("${profile.socksHost}:${profile.socksPort}")
            }
            Text(
                text = "Серверов маршрута: ${profile.upstreamHosts.size}",
                style = MaterialTheme.typography.bodyMedium,
                color = OzeroDesktopPalette.Text2,
            )
            profile.upstreamHosts.take(MAX_VISIBLE_UPSTREAM_HOSTS).forEach { host ->
                Text(host, style = MaterialTheme.typography.bodySmall, color = OzeroDesktopPalette.Text2)
            }
            if (profile.upstreamHosts.size > MAX_VISIBLE_UPSTREAM_HOSTS) {
                Text(
                    text = "И ещё ${profile.upstreamHosts.size - MAX_VISIBLE_UPSTREAM_HOSTS}",
                    style = MaterialTheme.typography.bodySmall,
                    color = OzeroDesktopPalette.Text2,
                )
            }
            Text(
                text = if (selectionSaved) {
                    "Выбор профиля сохранён. Для восстановления подключения потребуется повторный импорт JSON."
                } else {
                    "Будет сохранён только безопасный идентификатор выбора; JSON и ключи не сохраняются."
                },
                style = MaterialTheme.typography.bodySmall,
                color = OzeroDesktopPalette.Text2,
            )
            Button(
                onClick = onSaveSelection,
                enabled = !selectionSaved,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = OzeroDesktopPalette.StateConnected,
                    contentColor = OzeroDesktopPalette.Ink,
                ),
            ) {
                Text(if (selectionSaved) "Выбор сохранён" else "Сохранить выбранный профиль")
            }
        }
    }
}

@Composable
private fun ProfileMessageCard(message: String) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = OzeroDesktopPalette.GlassFill),
        border = BorderStroke(1.dp, OzeroDesktopPalette.GlassEdge),
    ) {
        Text(
            text = message,
            modifier = Modifier.padding(16.dp),
            style = MaterialTheme.typography.bodyMedium,
            color = OzeroDesktopPalette.Text2,
        )
    }
}

private const val MAX_VISIBLE_UPSTREAM_HOSTS = 5
