package ru.ozero.app.ui.settings

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

internal data class SettingsEngineLinks(
    val byeDpi: EngineSettingsLink,
    val urnetwork: EngineSettingsLink,
    val warp: EngineSettingsLink,
    val masque: EngineSettingsLink?,
    val fptn: EngineSettingsLink,
    val singbox: EngineSettingsLink,
    val opera: EngineSettingsLink,
    val gfVpn: EngineSettingsLink,
)

internal data class SettingsOverviewModel(
    val connection: SettingsConnectionContentModel,
    val engines: SettingsEngineLinks,
    val network: SettingsNetworkContentModel,
    val security: SettingsSecurityContentModel,
    val links: SettingsOverviewLinks,
)

@Composable
internal fun SettingsOverviewContent(
    model: SettingsOverviewModel,
    scrollState: LazyListState,
    modifier: Modifier = Modifier,
    securityBanner: @Composable () -> Unit = {},
) {
    LazyColumn(
        state = scrollState,
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(vertical = 8.dp),
    ) {
        item { SettingsConnectionContent(model.connection) }
        item { SectionDivider() }
        item {
            model.engines.let {
                EngineSettingsList(it.byeDpi, it.urnetwork, it.warp, it.masque, it.fptn, it.singbox, it.opera, it.gfVpn)
            }
        }
        item { SectionDivider() }
        item { SettingsNetworkContent(model.network) }
        item { SectionDivider() }
        item { SettingsSecurityContent(model.security, securityBanner) }
        item { SectionDivider() }
        item { SettingsOverviewLinksContent(model.links) }
    }
}
