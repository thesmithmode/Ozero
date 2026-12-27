@file:Suppress("TooManyFunctions", "LongParameterList")

package ru.ozero.app.ui.settings

import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.rememberLazyListState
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
import ru.ozero.app.ui.components.selectedTransportEngine
import ru.ozero.app.ui.components.visibleTransportEngine
import ru.ozero.app.ui.components.visibleTransportOrder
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
    onOpenFptnSettings: () -> Unit = {},
    onOpenSingboxSettings: () -> Unit = {},
    onOpenOperaSettings: () -> Unit = {},
    onOpenGfVpnSettings: () -> Unit = {},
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
            onOpenFptnSettings = onOpenFptnSettings,
            onOpenSingboxSettings = onOpenSingboxSettings,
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
    val connection = connectionModel(
        model.manualEngine, model.warpTransport, model.trafficMode,
        onManualEngineSelect, onTrafficModeSelect, nav.onOpenServers,
    )
    val autoLink = SettingsOverviewLink(
        stringResource(R.string.settings_auto_mode_open_title),
        stringResource(R.string.settings_auto_mode_open_summary),
        nav.onOpenAutoModeSettings,
        SettingsTestTags.AUTO_MODE_OPEN_ROW,
    )
    SettingsOverviewContent(
        model = SettingsOverviewModel(
            connection = connection.copy(links = connection.links + autoLink),
            engines = SettingsEngineLinks(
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
                masque = null,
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
            ),
            network = networkModel(model.ipv6Enabled, onIpv6Toggle, nav.onOpenAllowedApps),
            security = securityModel(model.autoStart, model.killswitchEnabled, onAutoStartToggle, onKillswitchToggle),
            links = SettingsOverviewLinks(
                history = SettingsOverviewLink(
                    stringResource(R.string.stats_history_title),
                    stringResource(R.string.stats_history_summary),
                    nav.onOpenStatsHistory,
                    "settings_stats_history_row",
                ),
                backup = SettingsOverviewLink(
                    stringResource(R.string.backup_title),
                    stringResource(R.string.backup_summary),
                    nav.onOpenBackup,
                    "settings_backup_row",
                ),
                language = SettingsOverviewLink(
                    stringResource(R.string.settings_language_title),
                    languageLabel(model.uiLocaleTag),
                    nav.onOpenLanguage,
                    SettingsTestTags.LANGUAGE_ROW,
                ),
                logs = SettingsOverviewLink(
                    stringResource(R.string.settings_logs), "", nav.onOpenLogs, SettingsTestTags.LOGS_ROW,
                ),
                about = SettingsOverviewLink(
                    stringResource(R.string.about_title), "", nav.onOpenAbout, "settings_about_row",
                ),
                aboutHeading = stringResource(R.string.settings_section_about),
                aboutHeadingTag = SettingsTestTags.SECTION_ABOUT,
            ),
        ),
        scrollState = rememberLazyListState(),
        modifier = Modifier.padding(padding),
        securityBanner = {
            if (model.killswitchEnabled && !model.alwaysOnBannerDismissed) {
                AlwaysOnVpnBanner(onAlwaysOnBannerDismissed)
            }
        },
    )
}

@Composable
private fun languageLabel(currentTag: String?): String {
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
    return stringResource(labelRes)
}

@Composable
private fun connectionModel(
    manualEngine: EngineId?,
    warpTransport: EngineId,
    trafficMode: TrafficMode,
    onManualEngineSelect: (EngineId?) -> Unit,
    onTrafficModeSelect: (TrafficMode) -> Unit,
    onOpenServers: () -> Unit,
): SettingsConnectionContentModel {
    return SettingsConnectionContentModel(
        heading = stringResource(R.string.settings_section_connection),
        headingTag = SettingsTestTags.SECTION_CONNECTION,
        error = null,
        trafficTitle = stringResource(R.string.settings_traffic_mode_title),
        trafficSummary = stringResource(R.string.settings_traffic_mode_summary),
        trafficOptions = listOf(
            SettingsRadioOption(
                stringResource(R.string.settings_traffic_mode_tun),
                trafficMode == TrafficMode.TUN,
                { onTrafficModeSelect(TrafficMode.TUN) },
                tag = SettingsTestTags.TRAFFIC_MODE_TUN,
            ),
            SettingsRadioOption(
                stringResource(R.string.settings_traffic_mode_proxy),
                trafficMode == TrafficMode.PROXY,
                { onTrafficModeSelect(TrafficMode.PROXY) },
                tag = SettingsTestTags.TRAFFIC_MODE_PROXY,
            ),
        ),
        engineTitle = stringResource(R.string.settings_manual_engine_title),
        engineSummary = stringResource(R.string.settings_manual_engine_summary),
        engineOptions = listOf(
            SettingsRadioOption(
                stringResource(R.string.settings_manual_engine_auto),
                manualEngine == null,
                { onManualEngineSelect(null) },
                tag = SettingsTestTags.MANUAL_ENGINE_AUTO,
            ),
        ) + visibleTransportOrder(EngineId.entries).map { engine ->
            SettingsRadioOption(
                engine.displayName,
                visibleTransportEngine(manualEngine) == engine,
                { onManualEngineSelect(selectedTransportEngine(engine, warpTransport)) },
                tag = SettingsTestTags.MANUAL_ENGINE_PREFIX + engine.name,
            )
        },
        links = listOf(
            SettingsOverviewLink(
                stringResource(R.string.settings_servers_title),
                stringResource(R.string.settings_servers_summary),
                onOpenServers,
                SettingsTestTags.SERVERS_ROW,
            ),
        ),
    )
}

@Composable
private fun networkModel(
    ipv6Enabled: Boolean,
    onIpv6Toggle: (Boolean) -> Unit,
    onOpenAllowedApps: () -> Unit,
): SettingsNetworkContentModel {
    return SettingsNetworkContentModel(
        heading = stringResource(R.string.settings_section_network),
        headingTag = SettingsTestTags.SECTION_NETWORK,
        ipv6 = SettingsSwitchOption(
            stringResource(R.string.settings_ipv6_title),
            stringResource(R.string.settings_ipv6_summary),
            ipv6Enabled,
            onIpv6Toggle,
            tag = SettingsTestTags.IPV6_SWITCH,
        ),
        allowedApps = SettingsOverviewLink(
            stringResource(R.string.settings_allowed_apps_title),
            stringResource(R.string.settings_allowed_apps_open_summary),
            onOpenAllowedApps,
            SettingsTestTags.ALLOWED_APPS_ROW,
        ),
    )
}

@Composable
private fun securityModel(
    autoStart: Boolean,
    killswitch: Boolean,
    onAutoStartToggle: (Boolean) -> Unit,
    onKillswitchToggle: (Boolean) -> Unit,
): SettingsSecurityContentModel {
    return SettingsSecurityContentModel(
        heading = stringResource(R.string.settings_section_security),
        headingTag = SettingsTestTags.SECTION_SECURITY,
        autoStart = SettingsSwitchOption(
            stringResource(R.string.settings_auto_start_title),
            stringResource(R.string.settings_auto_start_summary),
            autoStart,
            onAutoStartToggle,
            tag = SettingsTestTags.AUTO_START_SWITCH,
        ),
        killSwitch = SettingsSwitchOption(
            stringResource(R.string.settings_killswitch_title),
            stringResource(R.string.settings_killswitch_summary),
            killswitch,
            onKillswitchToggle,
            tag = SettingsTestTags.KILLSWITCH_SWITCH,
        ),
    )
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
