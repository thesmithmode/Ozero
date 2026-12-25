package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import ru.ozero.app.ui.settings.engines.GfVpnModeSelector
import ru.ozero.desktop.engines.gfvpn.GfVpnDesktopOptions
import ru.ozero.desktop.engines.gfvpn.GfVpnNodeSelector

/** Same four option ids, two-column layout and compact option cards as Android's GfVpnServerModes. */
@Composable
internal fun GfVpnModeCards(selection: String, enabled: Boolean, onSelect: (String) -> Unit) {
    val russian = LocalDesktopLanguageTag.current.startsWith("ru", ignoreCase = true)
    val labels = listOf(
        desktopString("gfvpn_auto"),
        desktopString("gfvpn_performance"),
        desktopString("gfvpn_reliability"),
        desktopString("gfvpn_whitelist"),
    )
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        GfVpnModeSelector(
            selection = selection,
            modes = GfVpnDesktopOptions.SERVER_MODES.zip(labels),
            enabled = enabled,
            onSelect = onSelect,
            testTagPrefix = DESKTOP_GFVPN_NODE_TEST_TAG_PREFIX,
        )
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
