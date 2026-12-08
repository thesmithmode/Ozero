package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
internal fun DesktopKillSwitchInfo(osName: String = System.getProperty("os.name").orEmpty()) {
    val platformDetail = when {
        osName.startsWith("Linux", ignoreCase = true) ->
            "В Linux правила маршрутизации TUN сохраняются при сбое туннеля."
        osName.startsWith("Windows", ignoreCase = true) ->
            "В Windows фильтры блокируют прямой выход трафика TUN при потере маршрута."
        else -> null
    }
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
        Text(text = "Kill switch", style = MaterialTheme.typography.bodyLarge)
        Text(text = "Отдельного переключателя нет.", style = MaterialTheme.typography.bodySmall)
        if (platformDetail != null) {
            Text(text = platformDetail, style = MaterialTheme.typography.bodySmall)
        }
    }
}
