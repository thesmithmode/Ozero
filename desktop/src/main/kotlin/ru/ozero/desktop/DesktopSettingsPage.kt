package ru.ozero.desktop

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import ru.ozero.app.ui.settings.EngineSettingsLink
import ru.ozero.app.ui.settings.EngineSettingsList
import ru.ozero.app.ui.settings.NavRow
import ru.ozero.app.ui.settings.SectionDivider
import ru.ozero.app.ui.settings.SectionHeader
import ru.ozero.app.ui.settings.SettingsNetworkContent
import ru.ozero.app.ui.settings.SettingsNetworkContentModel
import ru.ozero.app.ui.settings.SettingsSecurityContent
import ru.ozero.app.ui.settings.SettingsSecurityContentModel
import ru.ozero.app.ui.settings.SettingsSwitchOption
import ru.ozero.enginewarp.DnsPresets
import ru.ozero.app.ui.settings.SettingsOverviewLink
import ru.ozero.app.ui.settings.SettingsConnectionContent
import ru.ozero.app.ui.settings.SettingsConnectionContentModel
import ru.ozero.app.ui.settings.SettingsRadioOption
import ru.ozero.app.ui.settings.SettingsOverviewLinks
import ru.ozero.app.ui.settings.SettingsOverviewLinksContent
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Runtime
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopHostAdapter
import ru.ozero.desktop.settings.desktopCanSelectEngine
import ru.ozero.desktop.settings.desktopEngineForSelection
import ru.ozero.desktop.settings.desktopVisibleEngineId
import ru.ozero.desktop.settings.desktopVisibleEngines
import ru.ozero.desktop.settings.desktopKillSwitchOption
import ru.ozero.desktop.settings.LocalDesktopLanguageTag
import ru.ozero.desktop.settings.desktopGfVpnRuntimeNotice
import ru.ozero.desktop.settings.desktopLanguageLabelKey
import ru.ozero.desktop.settings.desktopOperaSummary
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
            gfVpnSupported = networkSettings.gfVpnSupported,
            onManualEngineSelect = onManualEngineSelect,
            preferencesError = preferencesError,
            onNavigate = onNavigate,
        )
        SettingsEngineDestinationsSection(networkSettings.gfVpnSupported, onNavigate)
        SettingsNetworkAndSecuritySection(
            networkSettings = networkSettings,
            autoStartEnabled = autoStartEnabled,
            autoStartUnavailableReason = autoStartUnavailableReason,
            autoStartError = autoStartError,
            onAutoStartToggle = onAutoStartToggle,
            onOpenSplitTunnel = onOpenSplitTunnel,
            onNavigate = onNavigate,
        )
        SettingsOverviewLinksContent(
            SettingsOverviewLinks(
                history = SettingsOverviewLink(desktopString("stats_history_title"), desktopString("stats_history_summary"), { onNavigate(SettingsDestination.TrafficStats) }),
                backup = SettingsOverviewLink(desktopString("backup_title"), desktopString("backup_summary"), { onNavigate(SettingsDestination.Backup) }),
                language = SettingsOverviewLink(desktopString("settings_language_title"), desktopString(desktopLanguageLabelKey(appearance.languageTag)), { onNavigate(SettingsDestination.Language) }, DesktopSettingsNavTestTags.LANGUAGE),
                logs = SettingsOverviewLink(desktopString("settings_logs"), "", { onNavigate(SettingsDestination.Logs) }),
                about = SettingsOverviewLink(desktopString("about_title"), "", { onNavigate(SettingsDestination.About) }),
                aboutHeading = desktopString("settings_section_about"),
            ),
        )
    }
}

@Composable
private fun SettingsConnectionSection(
    manualEngineId: String?,
    gfVpnSupported: Boolean,
    onManualEngineSelect: (String?) -> Unit,
    preferencesError: String?,
    onNavigate: (SettingsDestination) -> Unit,
) {
    SettingsConnectionContent(
        SettingsConnectionContentModel(
            heading = desktopString("settings_section_connection"),
            headingTag = null,
            error = preferencesError,
            trafficTitle = desktopString("settings_traffic_mode_title"),
            trafficSummary = desktopString("desktop_proxy_unavailable"),
            trafficOptions = listOf(
                SettingsRadioOption(desktopString("settings_traffic_mode_tun"), true, {}, tag = "desktop-settings-traffic-tun"),
                SettingsRadioOption(desktopString("settings_traffic_mode_proxy"), false, {}, enabled = false, tag = "desktop-settings-traffic-proxy"),
            ),
            engineTitle = desktopString("settings_manual_engine_title"),
            engineSummary = desktopString("settings_manual_engine_summary"),
            engineOptions = listOf(SettingsRadioOption(desktopString("settings_manual_engine_auto"), manualEngineId == null, { onManualEngineSelect(null) }, tag = "desktop-settings-engine-auto")) +
                desktopVisibleEngines.map { engine ->
                    SettingsRadioOption(engine.displayName, desktopVisibleEngineId(manualEngineId) == engine.name, { onManualEngineSelect(desktopEngineForSelection(engine.name, manualEngineId)) }, enabled = desktopCanSelectEngine(engine.name, gfVpnSupported), tag = "desktop-settings-engine-${engine.name.lowercase()}")
                },
            links = listOf(
                SettingsOverviewLink(desktopString("singbox_chain_title"), desktopString("singbox_chain_summary"), { onNavigate(SettingsDestination.Singbox) }),
                SettingsOverviewLink(desktopString("settings_auto_mode_open_title"), desktopString("settings_auto_mode_open_summary"), { onNavigate(SettingsDestination.AutoMode) }),
            ),
        ),
    )
}

/** Short reason under an engine row whose desktop runtime is missing; null when the engine works. */
internal fun desktopEngineRowUnavailableNote(
    destination: SettingsDestination,
    gfVpnSupported: Boolean = GfVpnV2Runtime.bundled().supported,
    languageTag: String = "ru",
): String? = when (destination) {
    SettingsDestination.GfVpn -> if (gfVpnSupported) null else desktopGfVpnRuntimeNotice(false, languageTag)
    else -> null
}

@Composable
private fun SettingsEngineDestinationsSection(gfVpnSupported: Boolean, onNavigate: (SettingsDestination) -> Unit) {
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
            "WARP · MASQUE",
        ) { onNavigate(SettingsDestination.Warp) },
        masque = null,
        fptn = EngineSettingsLink(
            desktopString("settings_fptn_title"),
            desktopString("settings_fptn_summary"),
        ) { onNavigate(SettingsDestination.Fptn) },
        singbox = EngineSettingsLink(
            desktopString("settings_singbox_title"),
            desktopString("settings_singbox_summary"),
        ) { onNavigate(SettingsDestination.Singbox) },
        opera = EngineSettingsLink(
            "Opera Proxy",
            desktopOperaSummary(),
        ) { onNavigate(SettingsDestination.Opera) },
        gfVpn = EngineSettingsLink(
            "gfVPN",
            desktopString("gfvpn_summary"),
            note = desktopEngineRowUnavailableNote(
                SettingsDestination.GfVpn,
                gfVpnSupported = gfVpnSupported,
                languageTag = LocalDesktopLanguageTag.current,
            ),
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
    val dnsPreset = DnsPresets.ALL.first { it.id == networkSettings.dnsPresetId }
    SettingsNetworkContent(
        SettingsNetworkContentModel(
            heading = desktopString("settings_section_network"),
            ipv6 = SettingsSwitchOption(
                title = desktopString("settings_ipv6_title"),
                summary = if (!networkSettings.ipv6.editable) {
                    "Изменение доступно после остановки VPN и завершения операций."
                } else if (networkSettings.ipv6.available) desktopString("settings_ipv6_summary") else desktopIpv6Summary(available = false),
                checked = networkSettings.ipv6.enabled,
                onCheckedChange = networkSettings.ipv6.onToggle,
                enabled = networkSettings.ipv6.editable,
                switchTag = "desktop-ipv6-toggle",
            ),
            error = networkSettings.ipv6.saveError,
            extraLinks = listOf(SettingsOverviewLink(desktopString("desktop_dns_tun"), "${dnsPreset.name} · ${dnsPreset.servers.first { '.' in it }}", { onNavigate(SettingsDestination.Dns) })),
            allowedApps = SettingsOverviewLink(desktopString("settings_allowed_apps_title"), desktopString("settings_allowed_apps_open_summary"), onOpenSplitTunnel),
        ),
    )
    SectionDivider()
    SettingsSecurityContent(
        SettingsSecurityContentModel(
            heading = desktopString("settings_section_security"),
            autoStart = SettingsSwitchOption(
                desktopString("settings_auto_start_title"),
                autoStartError ?: autoStartUnavailableReason ?: desktopString("settings_auto_start_summary"),
                autoStartEnabled,
                onAutoStartToggle,
                enabled = autoStartUnavailableReason == null,
            ),
            killSwitch = desktopKillSwitchOption(),
        ),
    )
    SectionDivider()
}

@Composable
internal fun SettingsDestinationPage(
    destination: SettingsDestination,
    modifier: Modifier = Modifier,
) {
    val message = when (destination) {
        SettingsDestination.GfVpn -> desktopGfVpnRuntimeNotice(
            GfVpnV2Runtime.bundled().supported,
            LocalDesktopLanguageTag.current,
        )
        SettingsDestination.Urnetwork -> desktopUrnetworkRuntimeNotice(
            UrnetworkDesktopHostAdapter.isSupportedPlatform(),
        )
        SettingsDestination.AutoMode,
        SettingsDestination.ByeDpi,
        SettingsDestination.Dns,
        SettingsDestination.Language,
        SettingsDestination.Fptn,
        SettingsDestination.Masque,
        SettingsDestination.Opera,
        SettingsDestination.Warp,
        SettingsDestination.Singbox,
        SettingsDestination.Logs,
        SettingsDestination.TrafficStats,
        SettingsDestination.Backup,
        SettingsDestination.About -> desktopString("desktop_settings_separate")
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
