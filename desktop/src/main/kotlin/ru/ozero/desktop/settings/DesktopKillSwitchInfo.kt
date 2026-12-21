package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

internal const val DESKTOP_KILLSWITCH_TAG = "desktop-killswitch-switch"

/**
 * Why the Android Killswitch switch is fixed «on» in the desktop build, or null when the platform
 * has no TUN protection (the switch is then shown off).
 */
internal fun desktopKillSwitchPlatformDetail(osName: String): String? = when {
    osName.startsWith("Linux", ignoreCase = true) ->
        "Защита действует во время активного полнотуннельного подключения: маршрут TUN блокирует обход VPN " +
            "при сбое. Без активного подключения системный трафик не блокируется; настройка отдельно не отключается."
    osName.startsWith("Windows", ignoreCase = true) ->
        "Защита действует во время активного полнотуннельного подключения или режима обхода локальной сети: " +
            "сетевые фильтры блокируют обход VPN при сбое. Без активного подключения трафик не блокируется; " +
            "настройка отдельно не отключается."
    else -> null
}

/** Android SettingsScreen Killswitch switch row; on desktop the protection is built into the TUN routing. */
@Composable
internal fun DesktopKillSwitchRow(osName: String = System.getProperty("os.name").orEmpty()) {
    val platformDetail = desktopKillSwitchPlatformDetail(osName)
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(modifier = Modifier.fillMaxWidth(0.78f)) {
            Text(text = desktopString("settings_killswitch_title"), style = MaterialTheme.typography.bodyLarge)
            Text(
                text = desktopString("settings_killswitch_summary"),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
            )
            if (platformDetail != null) {
                Text(
                    text = if (LocalDesktopLanguageTag.current == "ru") {
                        platformDetail
                    } else {
                        desktopString(
                            if (osName.startsWith("Linux", ignoreCase = true)) {
                                "desktop_kill_linux"
                            } else {
                                "desktop_kill_windows"
                            },
                        )
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                )
            }
        }
        Switch(
            checked = platformDetail != null,
            onCheckedChange = {},
            enabled = false,
            modifier = Modifier.testTag(DESKTOP_KILLSWITCH_TAG),
        )
    }
}
