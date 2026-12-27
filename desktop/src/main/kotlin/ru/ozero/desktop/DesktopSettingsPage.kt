package ru.ozero.desktop

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import ru.ozero.app.ui.settings.EngineSettingsLink
import ru.ozero.app.ui.settings.SettingsEngineLinks
import ru.ozero.app.ui.settings.SettingsOverviewContent
import ru.ozero.app.ui.settings.SettingsOverviewModel
import ru.ozero.app.ui.settings.SettingsNetworkContentModel
import ru.ozero.app.ui.settings.SettingsSecurityContentModel
import ru.ozero.app.ui.settings.SettingsSwitchOption
import ru.ozero.enginewarp.DnsPresets
import ru.ozero.app.ui.settings.SettingsOverviewLink
import ru.ozero.app.ui.settings.SettingsConnectionContentModel
import ru.ozero.app.ui.settings.SettingsRadioOption
import ru.ozero.app.ui.settings.SettingsOverviewLinks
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
    scrollState: LazyListState,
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
    val dnsPreset = DnsPresets.ALL.first { it.id == networkSettings.dnsPresetId }
    SettingsOverviewContent(
        model = SettingsOverviewModel(
            connection = desktopConnectionModel(
                manualEngineId, networkSettings.gfVpnSupported, onManualEngineSelect, preferencesError, onNavigate,
            ),
            engines = desktopEngineLinks(networkSettings.gfVpnSupported, onNavigate),
            network = SettingsNetworkContentModel(
                heading = desktopString("settings_section_network"),
                ipv6 = SettingsSwitchOption(
                    title = desktopString("settings_ipv6_title"),
                    summary = when {
                        !networkSettings.ipv6.editable -> "Изменение доступно после остановки VPN и завершения операций."
                        networkSettings.ipv6.available -> desktopString("settings_ipv6_summary")
                        else -> desktopIpv6Summary(available = false)
                    },
                    checked = networkSettings.ipv6.enabled,
                    onCheckedChange = networkSettings.ipv6.onToggle,
                    enabled = networkSettings.ipv6.editable,
                    switchTag = "desktop-ipv6-toggle",
                ),
                error = networkSettings.ipv6.saveError,
                extraLinks = listOf(
                    SettingsOverviewLink(
                        desktopString("desktop_dns_tun"),
                        "${dnsPreset.name} · ${dnsPreset.servers.first { '.' in it }}",
                        { onNavigate(SettingsDestination.Dns) },
                    ),
                ),
                allowedApps = SettingsOverviewLink(
                    desktopString("settings_allowed_apps_title"),
                    desktopString("settings_allowed_apps_open_summary"),
                    onOpenSplitTunnel,
                ),
            ),
            security = SettingsSecurityContentModel(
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
            links = SettingsOverviewLinks(
                history = SettingsOverviewLink(
                    desktopString("stats_history_title"), desktopString("stats_history_summary"),
                    { onNavigate(SettingsDestination.TrafficStats) },
                ),
                backup = SettingsOverviewLink(
                    desktopString("backup_title"), desktopString("backup_summary"),
                    { onNavigate(SettingsDestination.Backup) },
                ),
                language = SettingsOverviewLink(
                    desktopString("settings_language_title"), desktopString(desktopLanguageLabelKey(appearance.languageTag)),
                    { onNavigate(SettingsDestination.Language) }, DesktopSettingsNavTestTags.LANGUAGE,
                ),
                logs = SettingsOverviewLink(
                    desktopString("settings_logs"), "", { onNavigate(SettingsDestination.Logs) },
                ),
                about = SettingsOverviewLink(
                    desktopString("about_title"), "", { onNavigate(SettingsDestination.About) },
                ),
                aboutHeading = desktopString("settings_section_about"),
            ),
        ),
        scrollState = scrollState,
        modifier = modifier.testTag(DesktopSettingsNavTestTags.SCROLL_CONTAINER),
    )
}

@Composable
private fun desktopConnectionModel(
    manualEngineId: String?,
    gfVpnSupported: Boolean,
    onManualEngineSelect: (String?) -> Unit,
    preferencesError: String?,
    onNavigate: (SettingsDestination) -> Unit,
): SettingsConnectionContentModel = SettingsConnectionContentModel(
    heading = desktopString("settings_section_connection"),
    headingTag = null,
    error = preferencesError,
    trafficTitle = desktopString("settings_traffic_mode_title"),
    trafficSummary = desktopString("desktop_proxy_unavailable"),
    trafficOptions = listOf(
        SettingsRadioOption(desktopString("settings_traffic_mode_tun"), true, {}, tag = "desktop-settings-traffic-tun"),
        SettingsRadioOption(
            desktopString("settings_traffic_mode_proxy"), false, {}, enabled = false, tag = "desktop-settings-traffic-proxy",
        ),
    ),
    engineTitle = desktopString("settings_manual_engine_title"),
    engineSummary = desktopString("settings_manual_engine_summary"),
    engineOptions = listOf(
        SettingsRadioOption(
            desktopString("settings_manual_engine_auto"), manualEngineId == null,
            { onManualEngineSelect(null) }, tag = "desktop-settings-engine-auto",
        ),
    ) + desktopVisibleEngines.map { engine ->
        SettingsRadioOption(
            engine.displayName,
            desktopVisibleEngineId(manualEngineId) == engine.name,
            { onManualEngineSelect(desktopEngineForSelection(engine.name, manualEngineId)) },
            enabled = desktopCanSelectEngine(engine.name, gfVpnSupported),
            tag = "desktop-settings-engine-${engine.name.lowercase()}",
        )
    },
    links = listOf(
        SettingsOverviewLink(
            desktopString("singbox_chain_title"), desktopString("singbox_chain_summary"),
            { onNavigate(SettingsDestination.Singbox) },
        ),
        SettingsOverviewLink(
            desktopString("settings_auto_mode_open_title"), desktopString("settings_auto_mode_open_summary"),
            { onNavigate(SettingsDestination.AutoMode) },
        ),
    ),
)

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
private fun desktopEngineLinks(gfVpnSupported: Boolean, onNavigate: (SettingsDestination) -> Unit): SettingsEngineLinks =
    SettingsEngineLinks(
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
