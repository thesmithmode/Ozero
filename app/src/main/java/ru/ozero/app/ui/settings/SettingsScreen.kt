@file:Suppress("TooManyFunctions", "LongParameterList")

package ru.ozero.app.ui.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import android.content.Intent
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import ru.ozero.app.R
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.TrafficMode

@Suppress("LongParameterList")
@Composable
fun SettingsScreen(
    onBack: () -> Unit,
    onOpenAllowedApps: () -> Unit,
    onOpenServers: () -> Unit,
    onOpenAbout: () -> Unit = {},
    onOpenLogs: () -> Unit = {},
    onOpenByeDpiEngineSettings: () -> Unit = {},
    onOpenUrnetworkSettings: () -> Unit = {},
    onOpenWarpSettings: () -> Unit = {},
    onOpenMasqueSettings: () -> Unit = {},
    onOpenStatsHistory: () -> Unit = {},
    onOpenBackup: () -> Unit = {},
    onOpenAutoModeSettings: () -> Unit = {},
    onOpenLanguage: () -> Unit = {},
    onOpenMasterDnsSettings: () -> Unit = {},
    onOpenFptnSettings: () -> Unit = {},
    onOpenSingboxSettings: () -> Unit = {},
    onOpenOperaSettings: () -> Unit = {},
    onOpenGfVpnSettings: () -> Unit = {},
    onOpenTelegramWssSettings: () -> Unit = {},
    viewModel: SettingsViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    BackHandler(onBack = onBack)
    SettingsScreenContent(
        state = state,
        onBack = onBack,
        nav = SettingsNavActions(
            onOpenAllowedApps = onOpenAllowedApps,
            onOpenServers = onOpenServers,
            onOpenAbout = onOpenAbout,
            onOpenLogs = onOpenLogs,
            onOpenByeDpiEngineSettings = onOpenByeDpiEngineSettings,
            onOpenUrnetworkSettings = onOpenUrnetworkSettings,
            onOpenWarpSettings = onOpenWarpSettings,
            onOpenMasqueSettings = onOpenMasqueSettings,
            onOpenStatsHistory = onOpenStatsHistory,
            onOpenBackup = onOpenBackup,
            onOpenAutoModeSettings = onOpenAutoModeSettings,
            onOpenLanguage = onOpenLanguage,
            onOpenMasterDnsSettings = onOpenMasterDnsSettings,
            onOpenFptnSettings = onOpenFptnSettings,
            onOpenSingboxSettings = onOpenSingboxSettings,
            onOpenTelegramWssSettings = onOpenTelegramWssSettings,
            onOpenOperaSettings = onOpenOperaSettings,
            onOpenGfVpnSettings = onOpenGfVpnSettings,
        ),
        onIpv6Toggle = viewModel::onIpv6Toggle,
        onAutoStartToggle = viewModel::onAutoStartToggle,
        onKillswitchToggle = viewModel::onKillswitchToggle,
        onAlwaysOnBannerDismissed = viewModel::onAlwaysOnBannerDismissed,
        onManualEngineSelect = viewModel::onManualEngineSelect,
        onTrafficModeSelect = viewModel::onTrafficModeSelect,
    )
}

@Suppress("LongParameterList")
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreenContent(
    state: SettingsUiState,
    onBack: () -> Unit,
    nav: SettingsNavActions = SettingsNavActions(onOpenAllowedApps = {}, onOpenServers = {}),
    onIpv6Toggle: (Boolean) -> Unit,
    onAutoStartToggle: (Boolean) -> Unit,
    onKillswitchToggle: (Boolean) -> Unit = {},
    onAlwaysOnBannerDismissed: () -> Unit = {},
    onManualEngineSelect: (EngineId?) -> Unit,
    onTrafficModeSelect: (TrafficMode) -> Unit = {},
) {
    Scaffold(
        modifier = Modifier.testTag(SettingsTestTags.SCREEN),
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.settings_title)) },
                navigationIcon = {
                    IconButton(
                        onClick = onBack,
                        modifier = Modifier.testTag(SettingsTestTags.BACK),
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.settings_back),
                        )
                    }
                },
            )
        },
    ) { padding ->
        when (state) {
            SettingsUiState.Loading -> LoadingBody(padding)
            is SettingsUiState.Content ->
                ContentBody(
                    padding = padding,
                    model = state.model,
                    nav = nav,
                    onIpv6Toggle = onIpv6Toggle,
                    onAutoStartToggle = onAutoStartToggle,
                    onKillswitchToggle = onKillswitchToggle,
                    onAlwaysOnBannerDismissed = onAlwaysOnBannerDismissed,
                    onManualEngineSelect = onManualEngineSelect,
                    onTrafficModeSelect = onTrafficModeSelect,
                )
        }
    }
}

@Composable
private fun LoadingBody(padding: PaddingValues) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(padding),
        contentAlignment = Alignment.Center,
    ) {
        CircularProgressIndicator(modifier = Modifier.testTag(SettingsTestTags.LOADING))
    }
}

@Suppress("LongParameterList")
@Composable
private fun ContentBody(
    padding: PaddingValues,
    model: SettingsModel,
    nav: SettingsNavActions,
    onIpv6Toggle: (Boolean) -> Unit,
    onAutoStartToggle: (Boolean) -> Unit,
    onKillswitchToggle: (Boolean) -> Unit = {},
    onAlwaysOnBannerDismissed: () -> Unit = {},
    onManualEngineSelect: (EngineId?) -> Unit,
    onTrafficModeSelect: (TrafficMode) -> Unit = {},
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(padding),
        contentPadding = PaddingValues(vertical = 8.dp),
    ) {
        item {
            ConnectionSection(
                manualEngine = model.manualEngine,
                trafficMode = model.trafficMode,
                onManualEngineSelect = onManualEngineSelect,
                onTrafficModeSelect = onTrafficModeSelect,
                onOpenServers = nav.onOpenServers,
            )
        }
        item { AutoModeRow(onOpen = nav.onOpenAutoModeSettings) }
        item { SectionDivider() }
        item {
            EngineSettingsList(
                byeDpi = EngineSettingsLink(
                    stringResource(R.string.settings_byedpi_title),
                    stringResource(R.string.settings_byedpi_summary),
                    onOpen = nav.onOpenByeDpiEngineSettings,
                ),
                urnetwork = EngineSettingsLink(
                    stringResource(R.string.settings_urnetwork_title),
                    stringResource(R.string.settings_urnetwork_summary),
                    onOpen = nav.onOpenUrnetworkSettings,
                ),
                warp = EngineSettingsLink(
                    stringResource(R.string.settings_warp_title),
                    stringResource(R.string.settings_warp_summary),
                    onOpen = nav.onOpenWarpSettings,
                ),
                masque = EngineSettingsLink(
                    stringResource(R.string.masque_title),
                    stringResource(R.string.masque_summary),
                    onOpen = nav.onOpenMasqueSettings,
                ),
                masterDns = EngineSettingsLink(
                    stringResource(R.string.settings_masterdns_title),
                    stringResource(R.string.settings_masterdns_summary),
                    onOpen = nav.onOpenMasterDnsSettings,
                ),
                fptn = EngineSettingsLink(
                    stringResource(R.string.settings_fptn_title),
                    stringResource(R.string.settings_fptn_summary),
                    onOpen = nav.onOpenFptnSettings,
                ),
                singbox = EngineSettingsLink(
                    stringResource(R.string.settings_singbox_title),
                    stringResource(R.string.settings_singbox_summary),
                    onOpen = nav.onOpenSingboxSettings,
                ),
                telegramWss = EngineSettingsLink(
                    "Telegram WSS",
                    stringResource(R.string.tgwss_summary),
                    onOpen = nav.onOpenTelegramWssSettings,
                ),
                opera = EngineSettingsLink(
                    "Opera Proxy",
                    stringResource(R.string.settings_opera_summary),
                    onOpen = nav.onOpenOperaSettings,
                ),
                gfVpn = EngineSettingsLink(
                    EngineId.GFVPN.displayName,
                    stringResource(R.string.gfvpn_summary),
                    onOpen = nav.onOpenGfVpnSettings,
                ),
            )
        }
        item { SectionDivider() }
        item {
            NetworkSection(
                ipv6Enabled = model.ipv6Enabled,
                onIpv6Toggle = onIpv6Toggle,
                onOpenAllowedApps = nav.onOpenAllowedApps,
            )
        }
        item { SectionDivider() }
        item {
            SecuritySection(
                autoStart = model.autoStart,
                killswitch = model.killswitchEnabled,
                alwaysOnBannerDismissed = model.alwaysOnBannerDismissed,
                onAutoStartToggle = onAutoStartToggle,
                onKillswitchToggle = onKillswitchToggle,
                onAlwaysOnBannerDismiss = onAlwaysOnBannerDismissed,
            )
        }
        item { SectionDivider() }
        item { StatsHistorySection(onOpenStats = nav.onOpenStatsHistory) }
        item { SectionDivider() }
        item { BackupSection(onOpenBackup = nav.onOpenBackup) }
        item { SectionDivider() }
        item {
            LanguageNavRow(
                currentTag = model.uiLocaleTag,
                onOpen = nav.onOpenLanguage,
            )
        }
        item { SectionDivider() }
        item { LogsSection(onOpenLogs = nav.onOpenLogs) }
        item { SectionDivider() }
        item { AboutSection(onOpenAbout = nav.onOpenAbout) }
    }
}

@Composable
private fun AutoModeRow(onOpen: () -> Unit) {
    NavRow(
        title = stringResource(R.string.settings_auto_mode_open_title),
        summary = stringResource(R.string.settings_auto_mode_open_summary),
        tag = SettingsTestTags.AUTO_MODE_OPEN_ROW,
        onClick = onOpen,
    )
}

@Composable
private fun LanguageNavRow(
    currentTag: String?,
    onOpen: () -> Unit,
) {
    val labelRes = when (currentTag) {
        SettingsModel.LOCALE_RU -> R.string.settings_language_ru
        SettingsModel.LOCALE_EN -> R.string.settings_language_en
        SettingsModel.LOCALE_ZH_CN -> R.string.settings_language_zh_cn
        SettingsModel.LOCALE_ES -> R.string.settings_language_es
        SettingsModel.LOCALE_AR -> R.string.settings_language_ar
        SettingsModel.LOCALE_FR -> R.string.settings_language_fr
        SettingsModel.LOCALE_HI -> R.string.settings_language_hi
        SettingsModel.LOCALE_PT -> R.string.settings_language_pt
        SettingsModel.LOCALE_ID -> R.string.settings_language_id
        SettingsModel.LOCALE_DE -> R.string.settings_language_de
        SettingsModel.LOCALE_JA -> R.string.settings_language_ja
        else -> R.string.settings_language_system
    }
    NavRow(
        title = stringResource(R.string.settings_language_title),
        summary = stringResource(labelRes),
        tag = SettingsTestTags.LANGUAGE_ROW,
        enabled = true,
        onClick = onOpen,
    )
}

@Composable
private fun StatsHistorySection(onOpenStats: () -> Unit) {
    NavRow(
        title = stringResource(R.string.stats_history_title),
        summary = stringResource(R.string.stats_history_summary),
        tag = "settings_stats_history_row",
        onClick = onOpenStats,
        enabled = true,
    )
}

@Composable
private fun BackupSection(onOpenBackup: () -> Unit) {
    NavRow(
        title = stringResource(R.string.backup_title),
        summary = stringResource(R.string.backup_summary),
        tag = "settings_backup_row",
        onClick = onOpenBackup,
        enabled = true,
    )
}

@Composable
private fun LogsSection(onOpenLogs: () -> Unit) {
    androidx.compose.material3.OutlinedButton(
        onClick = onOpenLogs,
        modifier = Modifier.padding(horizontal = 16.dp).fillMaxWidth().testTag(SettingsTestTags.LOGS_ROW),
    ) {
        Text(stringResource(R.string.settings_logs))
    }
}

@Composable
private fun ConnectionSection(
    manualEngine: EngineId?,
    trafficMode: TrafficMode,
    onManualEngineSelect: (EngineId?) -> Unit,
    onTrafficModeSelect: (TrafficMode) -> Unit,
    onOpenServers: () -> Unit,
) {
    SectionHeader(stringResource(R.string.settings_section_connection), SettingsTestTags.SECTION_CONNECTION)
    SubsectionLabel(stringResource(R.string.settings_traffic_mode_title))
    Text(
        text = stringResource(R.string.settings_traffic_mode_summary),
        style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp),
    )
    RadioRow(
        selected = trafficMode == TrafficMode.TUN,
        label = stringResource(R.string.settings_traffic_mode_tun),
        tag = SettingsTestTags.TRAFFIC_MODE_TUN,
        onClick = { onTrafficModeSelect(TrafficMode.TUN) },
    )
    RadioRow(
        selected = trafficMode == TrafficMode.PROXY,
        label = stringResource(R.string.settings_traffic_mode_proxy),
        tag = SettingsTestTags.TRAFFIC_MODE_PROXY,
        onClick = { onTrafficModeSelect(TrafficMode.PROXY) },
    )
    SubsectionLabel(stringResource(R.string.settings_manual_engine_title))
    Text(
        text = stringResource(R.string.settings_manual_engine_summary),
        style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp),
    )
    RadioRow(
        selected = manualEngine == null,
        label = stringResource(R.string.settings_manual_engine_auto),
        tag = SettingsTestTags.MANUAL_ENGINE_AUTO,
        onClick = { onManualEngineSelect(null) },
    )
    EngineId.entries.forEach { engine ->
        RadioRow(
            selected = manualEngine == engine,
            label = engine.displayName,
            tag = SettingsTestTags.MANUAL_ENGINE_PREFIX + engine.name,
            onClick = { onManualEngineSelect(engine) },
        )
    }
    NavRow(
        title = stringResource(R.string.settings_servers_title),
        summary = stringResource(R.string.settings_servers_summary),
        tag = SettingsTestTags.SERVERS_ROW,
        onClick = onOpenServers,
        enabled = true,
    )
}

@Composable
private fun NetworkSection(
    ipv6Enabled: Boolean,
    onIpv6Toggle: (Boolean) -> Unit,
    onOpenAllowedApps: () -> Unit,
) {
    SectionHeader(stringResource(R.string.settings_section_network), SettingsTestTags.SECTION_NETWORK)
    SwitchRow(
        title = stringResource(R.string.settings_ipv6_title),
        summary = stringResource(R.string.settings_ipv6_summary),
        checked = ipv6Enabled,
        tag = SettingsTestTags.IPV6_SWITCH,
        onCheckedChange = onIpv6Toggle,
    )
    NavRow(
        title = stringResource(R.string.settings_allowed_apps_title),
        summary = stringResource(R.string.settings_allowed_apps_open_summary),
        tag = SettingsTestTags.ALLOWED_APPS_ROW,
        onClick = onOpenAllowedApps,
        enabled = true,
    )
}

@Composable
private fun SecuritySection(
    autoStart: Boolean,
    killswitch: Boolean,
    alwaysOnBannerDismissed: Boolean,
    onAutoStartToggle: (Boolean) -> Unit,
    onKillswitchToggle: (Boolean) -> Unit,
    onAlwaysOnBannerDismiss: () -> Unit,
) {
    SectionHeader(stringResource(R.string.settings_section_security), SettingsTestTags.SECTION_SECURITY)
    SwitchRow(
        title = stringResource(R.string.settings_auto_start_title),
        summary = stringResource(R.string.settings_auto_start_summary),
        checked = autoStart,
        tag = SettingsTestTags.AUTO_START_SWITCH,
        onCheckedChange = onAutoStartToggle,
    )
    SwitchRow(
        title = stringResource(R.string.settings_killswitch_title),
        summary = stringResource(R.string.settings_killswitch_summary),
        checked = killswitch,
        tag = SettingsTestTags.KILLSWITCH_SWITCH,
        onCheckedChange = onKillswitchToggle,
    )
    if (killswitch && !alwaysOnBannerDismissed) {
        AlwaysOnVpnBanner(onDismiss = onAlwaysOnBannerDismiss)
    }
}

@Composable
private fun AlwaysOnVpnBanner(onDismiss: () -> Unit) {
    val context = LocalContext.current
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
    ) {
        Row(
            modifier = Modifier.padding(start = 16.dp, top = 12.dp, end = 4.dp, bottom = 0.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.settings_always_on_banner_title),
                    style = MaterialTheme.typography.titleSmall,
                )
                Text(
                    text = stringResource(R.string.settings_always_on_banner_body),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
            IconButton(onClick = onDismiss) {
                Icon(
                    imageVector = Icons.Filled.Close,
                    contentDescription = null,
                )
            }
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(end = 8.dp, bottom = 4.dp),
            horizontalArrangement = Arrangement.End,
        ) {
            TextButton(
                onClick = {
                    runCatching {
                        context.startActivity(
                            Intent("android.net.vpn.SETTINGS")
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                        )
                    }
                },
            ) {
                Text(stringResource(R.string.settings_always_on_banner_configure))
            }
        }
    }
}

@Composable
private fun AboutSection(onOpenAbout: () -> Unit) {
    SectionHeader(stringResource(R.string.settings_section_about), SettingsTestTags.SECTION_ABOUT)
    NavRow(
        title = stringResource(R.string.about_title),
        summary = "",
        tag = "settings_about_row",
        onClick = onOpenAbout,
        enabled = true,
    )
}
