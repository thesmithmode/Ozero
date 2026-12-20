package ru.ozero.desktop

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import ru.ozero.app.ui.settings.EngineSettingsLink
import ru.ozero.app.ui.settings.EngineSettingsList
import ru.ozero.app.ui.settings.NavRow
import ru.ozero.app.ui.settings.RadioRow
import ru.ozero.app.ui.settings.SectionDivider
import ru.ozero.app.ui.settings.SectionHeader
import ru.ozero.app.ui.settings.SubsectionLabel
import ru.ozero.app.ui.settings.SwitchRow
import ru.ozero.desktop.engines.gfvpn.GfVpnDesktopRuntimeSupport
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Runtime
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopHostAdapter
import ru.ozero.desktop.settings.DESKTOP_SELECTABLE_ENGINE_IDS
import ru.ozero.desktop.settings.DESKTOP_TGWSS_BLOCKER_UI
import ru.ozero.desktop.settings.DesktopEngineOption
import ru.ozero.desktop.settings.DesktopKillSwitchRow
import ru.ozero.desktop.settings.desktopLanguageLabelKey
import ru.ozero.desktop.settings.desktopString

@Composable
internal fun SettingsPage(
    modifier: Modifier = Modifier,
    scrollState: ScrollState,
    appearance: DesktopSettingsAppearance,
    manualEngineId: String?,
    onManualEngineSelect: (String?) -> Unit,
    autoStartEnabled: Boolean,
    autoStartUnavailableReason: String?,
    autoStartError: String?,
    onAutoStartToggle: (Boolean) -> Unit,
    networkSettings: DesktopNetworkSettings,
    preferencesError: String?,
    onOpenServers: () -> Unit,
    onOpenSplitTunnel: () -> Unit,
    onNavigate: (SettingsDestination) -> Unit,
) {
    // Mirrors app/.../ui/settings/SettingsScreen.kt: same section order, Android string resources and row styles.
    Column(
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(scrollState)
            .testTag(DesktopSettingsNavTestTags.SCROLL_CONTAINER)
            .padding(vertical = 8.dp),
    ) {
        SettingsConnectionSection(
            manualEngineId = manualEngineId,
            onManualEngineSelect = onManualEngineSelect,
            onOpenServers = onOpenServers,
            onNavigate = onNavigate,
        )
        SettingsEngineDestinationsSection(onNavigate)
        SettingsNetworkAndSecuritySection(
            networkSettings = networkSettings,
            autoStartEnabled = autoStartEnabled,
            autoStartUnavailableReason = autoStartUnavailableReason,
            autoStartError = autoStartError,
            onAutoStartToggle = onAutoStartToggle,
            onOpenSplitTunnel = onOpenSplitTunnel,
            onNavigate = onNavigate,
        )
        SettingsHistoryAndBackupSection(preferencesError, onNavigate)
        NavRow(
            desktopString("settings_language_title"),
            desktopString(desktopLanguageLabelKey(appearance.languageTag)),
            onClick = { onNavigate(SettingsDestination.Language) },
            tag = DesktopSettingsNavTestTags.LANGUAGE,
        )
        SectionDivider()
        SettingsAboutSection(onNavigate)
    }
}

/**
 * Desktop has no Proxy runtime yet: every desktop engine is started behind the policy TUN.
 * The Android choice is shown with the reason instead of a silently dead control.
 */
internal const val DESKTOP_PROXY_MODE_UNAVAILABLE =
    "В ПК-версии пока доступен только режим TUN: движки запускаются за системным TUN, " +
        "отдельный локальный SOCKS5 для ручной настройки приложений ещё не реализован."

@Composable
private fun SettingsConnectionSection(
    manualEngineId: String?,
    onManualEngineSelect: (String?) -> Unit,
    onOpenServers: () -> Unit,
    onNavigate: (SettingsDestination) -> Unit,
) {
    SectionHeader(desktopString("settings_section_connection"))
    SubsectionLabel(desktopString("settings_traffic_mode_title"))
    Text(
        text = DESKTOP_PROXY_MODE_UNAVAILABLE,
        style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp),
    )
    RadioRow(
        selected = true,
        label = desktopString("settings_traffic_mode_tun"),
        onClick = {},
        tag = "desktop-settings-traffic-tun",
    )
    RadioRow(
        selected = false,
        label = desktopString("settings_traffic_mode_proxy"),
        enabled = false,
        onClick = {},
        tag = "desktop-settings-traffic-proxy",
    )
    SubsectionLabel(desktopString("settings_manual_engine_title"))
    Text(
        text = desktopString("settings_manual_engine_summary"),
        style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp),
    )
    RadioRow(
        selected = manualEngineId == null,
        label = desktopString("settings_manual_engine_auto"),
        onClick = { onManualEngineSelect(null) },
        tag = "desktop-settings-engine-auto",
    )
    DesktopEngineOption.entries.forEach { engine ->
        RadioRow(
            selected = manualEngineId == engine.name,
            label = engine.displayName,
            enabled = engine.name in DESKTOP_SELECTABLE_ENGINE_IDS,
            onClick = { onManualEngineSelect(engine.name) },
            tag = "desktop-settings-engine-${engine.name.lowercase()}",
        )
    }
    NavRow(
        desktopString("settings_servers_title"),
        desktopString("settings_servers_summary"),
        onClick = onOpenServers,
    )
    NavRow(
        desktopString("settings_auto_mode_open_title"),
        desktopString("settings_auto_mode_open_summary"),
        onClick = { onNavigate(SettingsDestination.AutoMode) },
    )
}

/** Short reason under an engine row whose desktop runtime is missing; null when the engine works. */
internal fun desktopEngineRowUnavailableNote(
    destination: SettingsDestination,
    gfVpnSupported: Boolean = GfVpnV2Runtime.bundled().supported,
): String? = when (destination) {
    SettingsDestination.GfVpn -> if (gfVpnSupported) null else GfVpnV2Runtime.UNSUPPORTED_MESSAGE
    SettingsDestination.TelegramWss -> DESKTOP_TGWSS_BLOCKER_UI.substringBefore('.') + "."
    else -> null
}

@Composable
private fun SettingsEngineDestinationsSection(onNavigate: (SettingsDestination) -> Unit) {
    SectionDivider()
    EngineSettingsList(
        byeDpi = EngineSettingsLink(
            desktopString("settings_byedpi_title"),
            desktopString("settings_byedpi_summary"),
        ) { onNavigate(SettingsDestination.ByeDpi) },
        urnetwork = EngineSettingsLink(
            desktopString("settings_urnetwork_title"),
            desktopString("settings_urnetwork_summary"),
        ) { onNavigate(SettingsDestination.Urnetwork) },
        warp = EngineSettingsLink(
            desktopString("settings_warp_title"),
            desktopString("settings_warp_summary"),
        ) { onNavigate(SettingsDestination.Warp) },
        masque = EngineSettingsLink(
            desktopString("masque_title"),
            desktopString("masque_summary"),
        ) { onNavigate(SettingsDestination.Masque) },
        masterDns = EngineSettingsLink(
            desktopString("settings_masterdns_title"),
            desktopString("settings_masterdns_summary"),
        ) { onNavigate(SettingsDestination.MasterDns) },
        fptn = EngineSettingsLink(
            desktopString("settings_fptn_title"),
            desktopString("settings_fptn_summary"),
        ) { onNavigate(SettingsDestination.Fptn) },
        singbox = EngineSettingsLink(
            desktopString("settings_singbox_title"),
            desktopString("settings_singbox_summary"),
        ) { onNavigate(SettingsDestination.Singbox) },
        telegramWss = EngineSettingsLink(
            "Telegram WSS",
            desktopString("tgwss_summary"),
            note = desktopEngineRowUnavailableNote(SettingsDestination.TelegramWss),
        ) { onNavigate(SettingsDestination.TelegramWss) },
        opera = EngineSettingsLink(
            "Opera Proxy",
            desktopString("settings_opera_summary"),
        ) { onNavigate(SettingsDestination.Opera) },
        gfVpn = EngineSettingsLink(
            "gfVPN",
            desktopString("gfvpn_summary"),
            note = desktopEngineRowUnavailableNote(SettingsDestination.GfVpn),
        ) { onNavigate(SettingsDestination.GfVpn) },
    )
    SectionDivider()
}

@Composable
private fun SettingsNetworkAndSecuritySection(
    networkSettings: DesktopNetworkSettings,
    autoStartEnabled: Boolean,
    autoStartUnavailableReason: String?,
    autoStartError: String?,
    onAutoStartToggle: (Boolean) -> Unit,
    onOpenSplitTunnel: () -> Unit,
    onNavigate: (SettingsDestination) -> Unit,
) {
    SectionHeader(desktopString("settings_section_network"))
    SwitchRow(
        title = desktopString("settings_ipv6_title"),
        summary = if (networkSettings.ipv6.available) {
            desktopString("settings_ipv6_summary")
        } else {
            desktopIpv6Summary(available = false)
        },
        checked = networkSettings.ipv6.enabled,
        enabled = true,
        onCheckedChange = networkSettings.ipv6.onToggle,
        switchTestTag = "desktop-ipv6-toggle",
    )
    // Desktop-only until the Karing-style routing section takes over policy-TUN DNS (direct and tunnel DNS).
    DesktopDnsSettingsEntry(networkSettings.dnsPresetId) { onNavigate(SettingsDestination.Dns) }
    NavRow(
        desktopString("settings_allowed_apps_title"),
        desktopString("settings_allowed_apps_open_summary"),
        onClick = onOpenSplitTunnel,
    )
    SectionDivider()
    SectionHeader(desktopString("settings_section_security"))
    SwitchRow(
        title = desktopString("settings_auto_start_title"),
        summary = autoStartError
            ?: autoStartUnavailableReason
            ?: desktopString("settings_auto_start_summary"),
        checked = autoStartEnabled,
        enabled = autoStartUnavailableReason == null,
        onCheckedChange = onAutoStartToggle,
    )
    DesktopKillSwitchRow()
    SectionDivider()
}

@Composable
private fun SettingsHistoryAndBackupSection(
    preferencesError: String?,
    onNavigate: (SettingsDestination) -> Unit,
) {
    NavRow(
        desktopString("stats_history_title"),
        desktopString("stats_history_summary"),
        onClick = { onNavigate(SettingsDestination.TrafficStats) },
    )
    if (preferencesError != null) {
        Text(
            text = preferencesError,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        )
    }
    SectionDivider()
    NavRow(
        desktopString("backup_title"),
        desktopString("backup_summary"),
        onClick = { onNavigate(SettingsDestination.Backup) },
    )
    SectionDivider()
}

@Composable
private fun SettingsAboutSection(onNavigate: (SettingsDestination) -> Unit) {
    OutlinedButton(
        onClick = { onNavigate(SettingsDestination.Logs) },
        modifier = Modifier.padding(horizontal = 16.dp).fillMaxWidth(),
    ) {
        Text(desktopString("settings_logs"))
    }
    SectionDivider()
    SectionHeader(desktopString("settings_section_about"))
    NavRow(desktopString("about_title"), "", onClick = { onNavigate(SettingsDestination.About) })
}

@Composable
internal fun SettingsDestinationPage(
    destination: SettingsDestination,
    modifier: Modifier = Modifier,
) {
    val message = when (destination) {
        SettingsDestination.GfVpn -> GfVpnDesktopRuntimeSupport.USER_NOTICE
        SettingsDestination.TelegramWss -> DESKTOP_TGWSS_BLOCKER_UI
        SettingsDestination.Urnetwork -> desktopUrnetworkRuntimeNotice(
            UrnetworkDesktopHostAdapter.isSupportedPlatform(),
        )
        SettingsDestination.AutoMode,
        SettingsDestination.ByeDpi,
        SettingsDestination.Dns,
        SettingsDestination.Language,
        SettingsDestination.Fptn,
        SettingsDestination.Masque,
        SettingsDestination.MasterDns,
        SettingsDestination.Opera,
        SettingsDestination.Warp,
        SettingsDestination.Singbox,
        SettingsDestination.Logs,
        SettingsDestination.TrafficStats,
        SettingsDestination.Backup,
        SettingsDestination.About -> "Для этого раздела доступен отдельный экран настроек."
    }
    Column(
        modifier = modifier.fillMaxWidth().padding(horizontal = 20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text(destination.title, style = MaterialTheme.typography.titleMedium)
        InfoCard(message)
    }
}

internal fun desktopUrnetworkRuntimeNotice(supportedPlatform: Boolean): String = if (supportedPlatform) {
    "Встроенный компонент URnetwork доступен на Windows и Linux x64, но передача трафика через " +
        "удалённую инфраструктуру ещё не проверена. Доступность зависит от условий " +
        "сервиса и учётной записи; перед первым запуском подтвердите условия."
} else {
    "Встроенный компонент URnetwork поддерживается только на Windows и Linux x64; " +
        "на этой системе он недоступен."
}
