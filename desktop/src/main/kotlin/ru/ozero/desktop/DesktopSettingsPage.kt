package ru.ozero.desktop

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import ru.ozero.desktop.engines.gfvpn.GfVpnDesktopRuntimeSupport
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Runtime
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopHostAdapter
import ru.ozero.desktop.settings.DESKTOP_SELECTABLE_ENGINE_IDS
import ru.ozero.desktop.settings.DESKTOP_TGWSS_BLOCKER_UI
import ru.ozero.desktop.settings.DesktopAppMode
import ru.ozero.desktop.settings.DesktopEngineOption
import ru.ozero.desktop.settings.DesktopWarpTransport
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
        DesktopAppModeSection(appearance.appMode, appearance.onAppModeSelected)
        SettingsDivider()
        SettingsConnectionSection(
            appMode = appearance.appMode,
            manualEngineId = manualEngineId,
            onManualEngineSelect = onManualEngineSelect,
            onOpenServers = onOpenServers,
            onNavigate = onNavigate,
        )
        SettingsEngineDestinationsSection(manualEngineId, onNavigate)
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
        SettingsNavRow(
            desktopString("settings_language_title"),
            desktopString(desktopLanguageLabelKey(appearance.languageTag)),
            onClick = { onNavigate(SettingsDestination.Language) },
            testTag = DesktopSettingsNavTestTags.LANGUAGE,
        )
        SettingsDivider()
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
    appMode: DesktopAppMode,
    manualEngineId: String?,
    onManualEngineSelect: (String?) -> Unit,
    onOpenServers: () -> Unit,
    onNavigate: (SettingsDestination) -> Unit,
) {
    SettingsSectionHeader(desktopString("settings_section_connection"))
    SettingsSubsectionLabel(desktopString("settings_traffic_mode_title"))
    Text(
        text = DESKTOP_PROXY_MODE_UNAVAILABLE,
        style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp),
    )
    SettingsRadioRow(
        selected = true,
        label = desktopString("settings_traffic_mode_tun"),
        onClick = {},
        testTag = "desktop-settings-traffic-tun",
    )
    SettingsRadioRow(
        selected = false,
        label = desktopString("settings_traffic_mode_proxy"),
        enabled = false,
        onClick = {},
        testTag = "desktop-settings-traffic-proxy",
    )
    SettingsSubsectionLabel(desktopString("settings_manual_engine_title"))
    Text(
        text = desktopString("settings_manual_engine_summary"),
        style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp),
    )
    SettingsRadioRow(
        selected = manualEngineId == null,
        label = desktopString("settings_manual_engine_auto"),
        onClick = { onManualEngineSelect(null) },
        testTag = "desktop-settings-engine-auto",
    )
    // WARP and MASQUE are one «WARP» row; the transport is picked on the WARP screen.
    DesktopEngineOption.entries.filterNot { it == DesktopEngineOption.MASQUE }.forEach { engine ->
        val warp = engine == DesktopEngineOption.WARP
        SettingsRadioRow(
            selected = if (warp) manualEngineId in DesktopWarpTransport.ENGINE_IDS else manualEngineId == engine.name,
            label = engine.displayName,
            enabled = engine.name in DESKTOP_SELECTABLE_ENGINE_IDS,
            onClick = {
                if (!warp || manualEngineId !in DesktopWarpTransport.ENGINE_IDS) onManualEngineSelect(engine.name)
            },
            testTag = "desktop-settings-engine-${engine.name.lowercase()}",
        )
    }
    SettingsNavRow(
        desktopString("settings_servers_title"),
        desktopString("settings_servers_summary"),
        onClick = onOpenServers,
    )
    if (appMode == DesktopAppMode.EXPERT) {
        SettingsNavRow(
            desktopString("settings_auto_mode_open_title"),
            desktopString("settings_auto_mode_open_summary"),
            onClick = { onNavigate(SettingsDestination.AutoMode) },
        )
    }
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
private fun SettingsEngineDestinationsSection(manualEngineId: String?, onNavigate: (SettingsDestination) -> Unit) {
    SettingsDivider()
    SettingsNavRow(
        desktopString("settings_byedpi_title"),
        desktopString("settings_byedpi_summary"),
        onClick = { onNavigate(SettingsDestination.ByeDpi) },
    )
    SettingsNavRow(
        desktopString("settings_urnetwork_title"),
        desktopString("settings_urnetwork_summary"),
        onClick = { onNavigate(SettingsDestination.Urnetwork) },
        testTag = DesktopSettingsNavTestTags.URNETWORK,
    )
    SettingsNavRow(
        desktopString("settings_warp_title"),
        desktopString("settings_warp_summary") + " · WireGuard / AmneziaWG · MASQUE",
        // Opens on the transport a manual WARP choice uses.
        onClick = {
            val masque = manualEngineId == DesktopEngineOption.MASQUE.name
            onNavigate(if (masque) SettingsDestination.Masque else SettingsDestination.Warp)
        },
        testTag = DesktopSettingsNavTestTags.WARP,
    )
    SettingsNavRow(
        desktopString("settings_masterdns_title"),
        desktopString("settings_masterdns_summary"),
        onClick = { onNavigate(SettingsDestination.MasterDns) },
    )
    SettingsNavRow(
        desktopString("settings_fptn_title"),
        desktopString("settings_fptn_summary"),
        onClick = { onNavigate(SettingsDestination.Fptn) },
    )
    SettingsNavRow(
        desktopString("settings_singbox_title"),
        desktopString("settings_singbox_summary"),
        onClick = { onNavigate(SettingsDestination.Singbox) },
        testTag = DesktopSettingsNavTestTags.SINGBOX,
    )
    SettingsNavRow(
        "Telegram WSS",
        desktopString("tgwss_summary"),
        onClick = { onNavigate(SettingsDestination.TelegramWss) },
        note = desktopEngineRowUnavailableNote(SettingsDestination.TelegramWss),
    )
    SettingsNavRow(
        "Opera Proxy",
        desktopString("settings_opera_summary"),
        onClick = { onNavigate(SettingsDestination.Opera) },
        testTag = DesktopSettingsNavTestTags.OPERA,
    )
    SettingsNavRow(
        "gfVPN",
        desktopString("gfvpn_summary"),
        onClick = { onNavigate(SettingsDestination.GfVpn) },
        note = desktopEngineRowUnavailableNote(SettingsDestination.GfVpn),
    )
    SettingsDivider()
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
    SettingsSectionHeader(desktopString("settings_section_network"))
    SettingsSwitchRow(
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
    SettingsNavRow(
        desktopString("settings_allowed_apps_title"),
        desktopString("settings_allowed_apps_open_summary"),
        onClick = onOpenSplitTunnel,
    )
    SettingsDivider()
    SettingsSectionHeader(desktopString("settings_section_security"))
    SettingsSwitchRow(
        title = desktopString("settings_auto_start_title"),
        summary = autoStartError
            ?: autoStartUnavailableReason
            ?: desktopString("settings_auto_start_summary"),
        checked = autoStartEnabled,
        enabled = autoStartUnavailableReason == null,
        onCheckedChange = onAutoStartToggle,
    )
    DesktopKillSwitchRow()
    SettingsDivider()
}

@Composable
private fun SettingsHistoryAndBackupSection(
    preferencesError: String?,
    onNavigate: (SettingsDestination) -> Unit,
) {
    SettingsNavRow(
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
    SettingsDivider()
    SettingsNavRow(
        desktopString("backup_title"),
        desktopString("backup_summary"),
        onClick = { onNavigate(SettingsDestination.Backup) },
    )
    SettingsDivider()
}

@Composable
private fun SettingsAboutSection(onNavigate: (SettingsDestination) -> Unit) {
    OutlinedButton(
        onClick = { onNavigate(SettingsDestination.Logs) },
        modifier = Modifier.padding(horizontal = 16.dp).fillMaxWidth(),
    ) {
        Text(desktopString("settings_logs"))
    }
    SettingsDivider()
    SettingsSectionHeader(desktopString("settings_section_about"))
    SettingsNavRow(desktopString("about_title"), "", onClick = { onNavigate(SettingsDestination.About) })
}

@Composable
private fun SettingsDivider() {
    HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
}

@Composable
internal fun SettingsSectionHeader(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.titleMedium,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
    )
}

@Composable
private fun SettingsSubsectionLabel(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodyLarge,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
    )
}

@Composable
internal fun SettingsRadioRow(
    selected: Boolean,
    label: String,
    hint: String? = null,
    enabled: Boolean = true,
    onClick: () -> Unit,
    testTag: String? = null,
) {
    val alpha = if (enabled) 1f else 0.5f
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .then(testTag?.let { Modifier.testTag(it) } ?: Modifier),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null, enabled = enabled)
        Column(modifier = Modifier.padding(start = 12.dp)) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = alpha),
            )
            if (hint != null) {
                Text(
                    text = hint,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = alpha * 0.6f),
                )
            }
        }
    }
}

@Composable
private fun SettingsSwitchRow(
    title: String,
    summary: String,
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    switchTestTag: String? = null,
) {
    val alpha = if (enabled) 1f else 0.5f
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(modifier = Modifier.fillMaxWidth(0.78f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = alpha),
            )
            Text(
                text = summary,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = alpha * 0.6f),
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            enabled = enabled,
            modifier = switchTestTag?.let { Modifier.testTag(it) } ?: Modifier,
        )
    }
}

@Composable
internal fun SettingsNavRow(
    title: String,
    summary: String,
    onClick: () -> Unit,
    testTag: String? = null,
    note: String? = null,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp)
            .then(if (testTag == null) Modifier else Modifier.testTag(testTag)),
    ) {
        Text(text = title, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
        Text(
            text = summary,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
        )
        if (note != null) {
            Text(text = note, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        }
    }
}

@Composable
private fun DesktopAppModeSection(
    currentMode: DesktopAppMode,
    onSelect: (DesktopAppMode) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .selectableGroup(),
    ) {
        SettingsSectionHeader(desktopString("settings_app_mode_title"))
        DesktopAppMode.entries.forEach { mode ->
            val key = if (mode == DesktopAppMode.SIMPLE) "settings_app_mode_simple" else "settings_app_mode_expert"
            SettingsRadioRow(
                selected = currentMode == mode,
                label = desktopString(key),
                hint = desktopString(key + "_hint"),
                onClick = { onSelect(mode) },
            )
        }
    }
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
