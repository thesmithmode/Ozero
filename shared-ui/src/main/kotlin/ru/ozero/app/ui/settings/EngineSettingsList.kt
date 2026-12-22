package ru.ozero.app.ui.settings

import androidx.compose.runtime.Composable

internal data class EngineSettingsLink(
    val title: String,
    val summary: String,
    val note: String? = null,
    val onOpen: () -> Unit,
)

@Composable
internal fun EngineSettingsList(
    byeDpi: EngineSettingsLink,
    urnetwork: EngineSettingsLink,
    warp: EngineSettingsLink,
    masque: EngineSettingsLink,
    masterDns: EngineSettingsLink? = null,
    fptn: EngineSettingsLink,
    singbox: EngineSettingsLink,
    telegramWss: EngineSettingsLink,
    opera: EngineSettingsLink,
    gfVpn: EngineSettingsLink,
) {
    EngineLink("settings_byedpi_engine_row", byeDpi)
    EngineLink("settings_urnetwork_row", urnetwork)
    EngineLink("settings_warp_row", warp)
    EngineLink("settings_masque_row", masque)
    masterDns?.let { EngineLink("settings_masterdns_row", it) }
    EngineLink("settings_fptn_row", fptn)
    EngineLink("settings_singbox_row", singbox)
    EngineLink("settings_tgwss_row", telegramWss)
    EngineLink("settings_opera_row", opera)
    EngineLink("settings_gfvpn_row", gfVpn)
}

@Composable
private fun EngineLink(tag: String, link: EngineSettingsLink) {
    NavRow(link.title, link.summary, tag = tag, note = link.note, onClick = link.onOpen)
}
