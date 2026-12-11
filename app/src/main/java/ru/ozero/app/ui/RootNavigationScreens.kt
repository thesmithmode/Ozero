package ru.ozero.app.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.compositionLocalOf
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import ru.ozero.app.ui.about.AboutScreen
import ru.ozero.app.ui.backup.BackupScreen
import ru.ozero.app.ui.logs.LogsScreen
import ru.ozero.app.ui.servers.ServersScreen
import ru.ozero.app.ui.settings.AutoModeSettingsScreen
import ru.ozero.app.ui.settings.LanguageScreen
import ru.ozero.app.ui.settings.SettingsScreen
import ru.ozero.app.ui.settings.engines.ByeDpiEngineSettingsScreen
import ru.ozero.app.ui.settings.engines.FptnEngineSettingsScreen
import ru.ozero.app.ui.settings.engines.MasqueSettingsScreen
import ru.ozero.app.ui.settings.engines.MasterDnsSettingsScreen
import ru.ozero.app.ui.settings.engines.OperaEngineSettingsScreen
import ru.ozero.app.ui.settings.engines.TelegramWssSettingsScreen
import ru.ozero.app.ui.settings.engines.UrnetworkEngineSettingsScreen
import ru.ozero.app.ui.settings.engines.UrnetworkSharedTrafficScreen
import ru.ozero.app.ui.settings.engines.WarpEngineSettingsScreen
import ru.ozero.app.ui.settings.engines.singbox.SingboxAdvancedSettingsScreen
import ru.ozero.app.ui.settings.engines.singbox.SingboxEngineSettingsScreen
import ru.ozero.app.ui.splittunnel.SplitTunnelScreen
import ru.ozero.app.ui.stats.TrafficStatsScreen
import ru.ozero.app.ui.strategy.StrategyTestScreen

internal typealias RootNavigationDestinationRendererFactory =
    (MainViewModel) -> RootNavigationDestinationRenderer

internal val LocalRootNavigationDestinationRendererFactory =
    compositionLocalOf<RootNavigationDestinationRendererFactory> { ::rootNavigationScreensRenderer }

internal fun rootNavigationScreensRenderer(viewModel: MainViewModel): RootNavigationDestinationRenderer =
    { destination -> RootNavigationScreens(destination, viewModel) }

@Composable
internal fun RootNavigationScreens(
    destination: RootNavigationDestination,
    viewModel: MainViewModel,
) {
    when (destination.screen) {
        TopScreen.Settings -> SettingsScreen(
            onBack = destination.onBack,
            onOpenAllowedApps = { destination.open(TopScreen.SplitTunnel) },
            onOpenServers = { destination.open(TopScreen.Servers) },
            onOpenAbout = { destination.open(TopScreen.About) },
            onOpenLogs = { destination.open(TopScreen.Logs) },
            onOpenByeDpiEngineSettings = { destination.open(TopScreen.ByeDpiEngineSettings) },
            onOpenUrnetworkSettings = { destination.open(TopScreen.UrnetworkEngineSettings) },
            onOpenWarpSettings = { destination.open(TopScreen.WarpEngineSettings) },
            onOpenMasqueSettings = { destination.open(TopScreen.MasqueSettings) },
            onOpenMasterDnsSettings = { destination.open(TopScreen.MasterDnsSettings) },
            onOpenFptnSettings = { destination.open(TopScreen.FptnSettings) },
            onOpenSingboxSettings = { destination.open(TopScreen.SingboxSettings) },
            onOpenTelegramWssSettings = { destination.open(TopScreen.TelegramWssSettings) },
            onOpenOperaSettings = { destination.open(TopScreen.OperaSettings) },
            onOpenGfVpnSettings = { destination.open(TopScreen.GfVpnSettings) },
            onOpenStatsHistory = { destination.open(TopScreen.StatsHistory) },
            onOpenBackup = { destination.open(TopScreen.Backup) },
            onOpenAutoModeSettings = { destination.open(TopScreen.AutoModeSettings) },
            onOpenLanguage = { destination.open(TopScreen.Language) },
        )
        TopScreen.AutoModeSettings -> AutoModeSettingsScreen(onBack = destination.onBack)
        TopScreen.Language -> LanguageScreen(onBack = destination.onBack)
        TopScreen.Backup -> BackupScreen(onBack = destination.onBack)
        TopScreen.Logs -> LogsScreen(onBack = destination.onBack)
        TopScreen.SplitTunnel -> SplitTunnelScreen(onBack = destination.onBack)
        TopScreen.Servers -> ServersScreen(onBack = destination.onBack)
        TopScreen.About -> AboutScreen(onBack = destination.onBack)
        TopScreen.ByeDpiEngineSettings -> ByeDpiEngineSettingsScreen(
            onBack = destination.onBack,
            onOpenStrategyTest = { destination.open(TopScreen.StrategyTest) },
        )
        TopScreen.UrnetworkEngineSettings -> UrnetworkEngineSettingsScreen(
            onBack = destination.onBack,
            onOpenSharedTraffic = { destination.open(TopScreen.UrnetworkSharedTraffic) },
        )
        TopScreen.UrnetworkSharedTraffic -> UrnetworkSharedTrafficScreen(onBack = destination.onBack)
        TopScreen.WarpEngineSettings -> WarpEngineSettingsScreen(onBack = destination.onBack)
        TopScreen.MasqueSettings -> MasqueSettingsScreen(onBack = destination.onBack)
        TopScreen.MasterDnsSettings -> MasterDnsSettingsScreen(onBack = destination.onBack)
        TopScreen.FptnSettings -> FptnEngineSettingsScreen(onBack = destination.onBack)
        TopScreen.OperaSettings -> OperaEngineSettingsScreen(onBack = destination.onBack)
        TopScreen.GfVpnSettings -> ru.ozero.app.ui.settings.engines.GfVpnSettingsScreen(
            onBack = destination.onBack,
            onOpenSplitTunnel = { destination.open(TopScreen.SplitTunnel) },
        )
        TopScreen.SingboxSettings -> SingboxEngineSettingsScreen(
            onBack = destination.onBack,
            onOpenAdvanced = { destination.open(TopScreen.SingboxAdvancedSettings) },
        )
        TopScreen.SingboxAdvancedSettings -> SingboxAdvancedSettingsScreen(onBack = destination.onBack)
        TopScreen.TelegramWssSettings -> {
            val state by viewModel.state.collectAsStateWithLifecycle()
            val trafficMode by viewModel.trafficMode.collectAsStateWithLifecycle()
            TelegramWssSettingsScreen(
                state = state,
                trafficMode = trafficMode,
                onBack = destination.onBack,
                onOpenSplitTunnel = { destination.open(TopScreen.SplitTunnel) },
                onOpenWarp = { destination.open(TopScreen.WarpEngineSettings) },
            )
        }
        TopScreen.StrategyTest -> StrategyTestScreen(onBack = destination.onBack)
        TopScreen.StatsHistory -> TrafficStatsScreen(onBack = destination.onBack)
        TopScreen.Main -> MainScreen(
            viewModel = viewModel,
            onConnectClick = destination.onConnectClick,
            onOpenSettings = { destination.open(TopScreen.Settings) },
            onOpenSplitTunnel = { destination.open(TopScreen.SplitTunnel) },
            onOpenEngineParams = destination.onOpenEngineParams,
        )
    }
}
