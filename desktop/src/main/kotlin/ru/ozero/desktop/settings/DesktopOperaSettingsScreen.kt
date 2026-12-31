package ru.ozero.desktop.settings

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import ru.ozero.app.ui.settings.engines.OperaLabels
import ru.ozero.app.ui.settings.engines.OperaServerItem
import ru.ozero.app.ui.settings.engines.OperaSettingsScreen
import ru.ozero.desktop.engines.opera.OperaDesktopRegion
import ru.ozero.desktop.engines.opera.OperaDesktopSelection
import ru.ozero.desktop.engines.opera.OperaDesktopServerListState

internal const val DESKTOP_OPERA_SCROLL_CONTAINER_TAG = "desktop-opera-settings-scroll"

/**
 * Mirrors app/.../settings/engines/OperaEngineSettingsScreen.kt: summary, auto-mode switch, region chips,
 * automatic selection or a server picked from the region catalog. Every choice is saved immediately.
 */
@Composable
fun DesktopOperaSettingsScreen(
    region: String,
    selection: String,
    serverAddress: String?,
    serverList: OperaDesktopServerListState,
    autoEnabled: Boolean,
    saveError: String?,
    onAutoEnabledChange: (Boolean) -> Unit,
    onCheckServers: (region: String) -> Unit,
    onSave: (region: String, selection: String, serverAddress: String?) -> Boolean,
    modifier: Modifier = Modifier,
    scrollState: ScrollState = rememberScrollState(),
    onBack: () -> Unit = {},
    onSelectAddress: (String, String?) -> Unit = { expectedRegion, address ->
        onSave(expectedRegion, selection, address)
    },
) {
    LaunchedEffect(region, serverList.region) {
        if (serverList.region != region) onCheckServers(region)
    }
    OperaSettingsScreen(
        backLabel = desktopString("settings_back"),
        onBack = onBack,
        labels = operaLabels(serverAddress),
        autoEnabled = autoEnabled,
        region = region,
        selection = selection,
        serverAddress = serverAddress,
        loading = serverList.loading || serverList.region != region,
        failed = serverList.failed,
        servers = serverList.servers.map { server ->
            OperaServerItem(
                country = server.countryName.ifBlank { server.countryCode },
                host = server.host,
                address = server.address,
                selection = server.selection,
            )
        },
        onAuto = onAutoEnabledChange,
        onRegion = { if (region != it) onSave(it, selection, null) },
        onSelection = { onSave(region, it, null) },
        onAddress = { onSelectAddress(region, it) },
        onRetry = { onCheckServers(region) },
        modifier = modifier.testTag(DESKTOP_OPERA_SCROLL_CONTAINER_TAG),
        saveError = saveError,
        scrollState = scrollState,
    )
}

internal fun desktopOperaSummary(languageTag: String): String =
    DesktopStrings.get("settings_opera_summary", languageTag)

@Composable
internal fun desktopOperaSummary(): String = desktopOperaSummary(LocalDesktopLanguageTag.current)

@Composable
private fun operaLabels(serverAddress: String?) = OperaLabels(
    summary = desktopOperaSummary(),
    auto = desktopString("masque_auto_enabled"),
    region = desktopString("opera_region"),
    selection = desktopString("opera_selection"),
    automatic = desktopString("opera_auto_selection"),
    servers = desktopString("opera_servers_title"),
    checking = desktopString("opera_checking_servers"),
    failed = desktopString("opera_servers_load_error"),
    retry = desktopString("opera_test_servers"),
    empty = desktopString("opera_servers_empty"),
    regions = OperaDesktopRegion.entries.map { it.name to desktopString(it.labelKey()) },
    strategies = OperaDesktopSelection.entries.map { it.name to desktopString(it.labelKey()) },
    selectedServer = serverAddress?.let { desktopString("opera_selected_server", it.substringAfter(',')) },
)

private fun OperaDesktopRegion.labelKey(): String = when (this) {
    OperaDesktopRegion.EU -> "opera_region_europe"
    OperaDesktopRegion.AS -> "opera_region_asia"
    OperaDesktopRegion.AM -> "opera_region_americas"
}

private fun OperaDesktopSelection.labelKey(): String = when (this) {
    OperaDesktopSelection.FIRST -> "opera_first"
    OperaDesktopSelection.RANDOM -> "opera_random"
    OperaDesktopSelection.FASTEST -> "opera_fastest"
}
