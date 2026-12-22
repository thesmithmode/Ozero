package ru.ozero.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import ru.ozero.enginescore.EngineId

internal fun engineParamsTarget(engineId: EngineId?): TopScreen = when (engineId) {
    null -> TopScreen.AutoModeSettings
    EngineId.WARP -> TopScreen.WarpEngineSettings
    EngineId.MASQUE -> TopScreen.MasqueSettings
    EngineId.URNETWORK -> TopScreen.UrnetworkEngineSettings
    EngineId.BYEDPI -> TopScreen.ByeDpiEngineSettings
    EngineId.FPTN -> TopScreen.FptnSettings
    EngineId.SINGBOX -> TopScreen.SingboxSettings
    EngineId.TGWSS -> TopScreen.TelegramWssSettings
    EngineId.OPERA -> TopScreen.OperaSettings
    EngineId.GFVPN -> TopScreen.GfVpnSettings
}

internal val screenHistorySaver = listSaver<List<TopScreen>, String>(
    save = { screens -> screens.map { it.name } },
    restore = { names ->
        names.mapNotNull { name -> TopScreen.entries.firstOrNull { it.name == name } }
            .ifEmpty { listOf(TopScreen.Main) }
    },
)

internal data class RootNavigationDestination(
    val screen: TopScreen,
    val onBack: () -> Unit,
    val onConnectClick: () -> Unit,
    val onOpenEngineParams: (EngineId?) -> Unit,
    val destinations: Map<TopScreen, () -> Unit>,
) {
    fun open(target: TopScreen) {
        checkNotNull(destinations[target]) { "No navigation action from $screen to $target" }.invoke()
    }
}

internal typealias RootNavigationDestinationRenderer = @Composable (RootNavigationDestination) -> Unit

@Composable
fun RootNavigation(
    viewModel: MainViewModel,
    onConnectClick: () -> Unit,
) {
    val destinationRenderer = LocalRootNavigationDestinationRendererFactory.current(viewModel)
    RootNavigationHost(onConnectClick, destinationRenderer)
}

@Composable
private fun RootNavigationHost(
    onConnectClick: () -> Unit,
    destinationRenderer: RootNavigationDestinationRenderer,
) {
    var history by rememberSaveable(stateSaver = screenHistorySaver) { mutableStateOf(listOf(TopScreen.Main)) }
    val screen = history.last()
    fun navigate(target: TopScreen) {
        history = history + target
    }
    fun back() {
        if (history.size > 1) history = history.dropLast(1)
    }
    BackHandler(enabled = history.size > 1) { back() }
    val stateHolder = rememberSaveableStateHolder()
    stateHolder.SaveableStateProvider(key = screen.name) {
        NavigationContent(screen, onConnectClick, ::navigate, ::back, destinationRenderer)
    }
}

private fun destinationActions(
    screen: TopScreen,
    navigate: (TopScreen) -> Unit,
): Map<TopScreen, () -> Unit> {
    val targets = when (screen) {
        TopScreen.Main -> listOf(TopScreen.Settings, TopScreen.SplitTunnel)
        TopScreen.Settings -> listOf(
            TopScreen.SplitTunnel,
            TopScreen.Servers,
            TopScreen.About,
            TopScreen.Logs,
            TopScreen.ByeDpiEngineSettings,
            TopScreen.UrnetworkEngineSettings,
            TopScreen.WarpEngineSettings,
            TopScreen.MasqueSettings,
            TopScreen.FptnSettings,
            TopScreen.SingboxSettings,
            TopScreen.TelegramWssSettings,
            TopScreen.OperaSettings,
            TopScreen.GfVpnSettings,
            TopScreen.StatsHistory,
            TopScreen.Backup,
            TopScreen.AutoModeSettings,
            TopScreen.Language,
        )
        TopScreen.ByeDpiEngineSettings -> listOf(TopScreen.StrategyTest)
        TopScreen.UrnetworkEngineSettings -> listOf(TopScreen.UrnetworkSharedTraffic)
        TopScreen.GfVpnSettings -> listOf(TopScreen.SplitTunnel)
        TopScreen.SingboxSettings -> listOf(TopScreen.SingboxAdvancedSettings)
        TopScreen.TelegramWssSettings -> listOf(TopScreen.SplitTunnel, TopScreen.WarpEngineSettings)
        else -> emptyList()
    }
    return targets.associateWith { target -> { navigate(target) } }
}

@Composable
private fun NavigationContent(
    screen: TopScreen,
    onConnectClick: () -> Unit,
    navigate: (TopScreen) -> Unit,
    back: () -> Unit,
    destinationRenderer: RootNavigationDestinationRenderer,
) {
    val destination = RootNavigationDestination(
        screen = screen,
        onBack = back,
        onConnectClick = onConnectClick,
        onOpenEngineParams = { engineId -> navigate(engineParamsTarget(engineId)) },
        destinations = destinationActions(screen, navigate),
    )
    destinationRenderer(destination)
}
