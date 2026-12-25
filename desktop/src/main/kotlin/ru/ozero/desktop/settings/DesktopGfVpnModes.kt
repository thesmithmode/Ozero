package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import ru.ozero.app.ui.settings.SettingsOptionCard
import ru.ozero.desktop.engines.gfvpn.GfVpnDesktopOptions
import ru.ozero.desktop.engines.gfvpn.GfVpnNodeSelector

/** Same four option ids, two-column layout and compact option cards as Android's GfVpnServerModes. */
@Composable
internal fun GfVpnModeCards(selection: String, enabled: Boolean, onSelect: (String) -> Unit) {
    val russian = LocalDesktopLanguageTag.current.startsWith("ru", ignoreCase = true)
    val labels = if (russian) {
        listOf("Авто", "Быстро", "Надёжно", "Белый список")
    } else {
        listOf("Auto", "Fast", "Reliable", "Allowlist")
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        GfVpnDesktopOptions.SERVER_MODES.zip(labels).chunked(2).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                row.forEach { (value, label) ->
                    SettingsOptionCard(
                        label = label,
                        selected = value == selection,
                        enabled = enabled,
                        onClick = { onSelect(value) },
                        modifier = Modifier.weight(1f).testTag(DESKTOP_GFVPN_NODE_TEST_TAG_PREFIX + value),
                        compact = true,
                    )
                }
            }
        }
        val hint = when (selection) {
            GfVpnNodeSelector.WHITELIST -> if (russian) {
                "Только добавленные пакеты белых списков Cyberportal. Доступность зависит от сети."
            } else {
                "Only added Cyberportal allowlist packs. Availability depends on your network."
            }
            GfVpnNodeSelector.PERFORMANCE -> if (russian) "Короткая проверка задержки." else "Short latency check."
            GfVpnNodeSelector.RELIABILITY -> if (russian) {
                "Сначала недавно работавший сервер, затем другие адреса."
            } else {
                "Prefer a recently working server, then try different addresses."
            }
            GfVpnNodeSelector.AUTO -> desktopString("desktop_gfvpn_fastest")
            else -> null
        }
        if (hint != null) Text(hint, style = MaterialTheme.typography.bodySmall)
    }
}
