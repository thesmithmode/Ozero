package ru.ozero.desktop.settings

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import ru.ozero.app.ui.settings.engines.GfVpnModeSection
import ru.ozero.desktop.engines.gfvpn.GfVpnDesktopOptions
import ru.ozero.desktop.engines.gfvpn.GfVpnNodeSelector

/** Same four option ids, two-column layout and compact option cards as Android's GfVpnServerModes. */
@Composable
internal fun DesktopGfVpnServerModes(selection: String, enabled: Boolean, onSelect: (String) -> Unit) {
    val labels = listOf(
        desktopString("gfvpn_auto"),
        desktopString("gfvpn_performance"),
        desktopString("gfvpn_reliability"),
        desktopString("gfvpn_whitelist"),
    )
    GfVpnModeSection(
        title = desktopString("gfvpn_server_selection"),
        hint = desktopString("gfvpn_mode_country_hint"),
        selection = selection,
        modes = GfVpnDesktopOptions.SERVER_MODES.zip(labels),
        enabled = enabled,
        onSelect = onSelect,
        testTagPrefix = DESKTOP_GFVPN_NODE_TEST_TAG_PREFIX,
    )
}

@Composable
internal fun GfVpnModeHint(selection: String) {
    val hint = when (selection) {
        GfVpnNodeSelector.WHITELIST -> desktopString("desktop_engine_gfvpn_whitelist_hint")
        GfVpnNodeSelector.PERFORMANCE -> desktopString("desktop_engine_gfvpn_performance_hint")
        GfVpnNodeSelector.RELIABILITY -> desktopString("desktop_engine_gfvpn_reliability_hint")
        GfVpnNodeSelector.AUTO -> desktopString("desktop_gfvpn_fastest")
        else -> null
    }
    if (hint != null) Text(hint, style = MaterialTheme.typography.bodySmall)
}
