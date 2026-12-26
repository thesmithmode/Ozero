package ru.ozero.app.ui.settings.engines

import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable

data class GfVpnMainState(
    val labels: GfVpnOverviewLabels,
    val editable: Boolean,
    val countryTitle: String,
    val advancedTitle: String,
)

data class GfVpnMainActions(
    val onOpenSplitTunnel: () -> Unit,
    val onOpenAdvanced: () -> Unit,
)

@Composable
fun GfVpnAdvancedButton(title: String, onClick: () -> Unit) {
    IconButton(onClick = onClick) {
        Icon(Icons.Filled.Settings, contentDescription = title)
    }
}

fun LazyListScope.gfVpnMainScreen(
    state: GfVpnMainState,
    actions: GfVpnMainActions,
    modes: @Composable () -> Unit,
    countries: LazyListScope.() -> Unit,
) {
    item("gfvpn-overview") {
        GfVpnSettingsOverview(state.labels, state.editable, actions.onOpenSplitTunnel, modes)
    }
    item("gfvpn-country-heading") {
        HorizontalDivider()
    }
    item("gfvpn-country-title") { GfVpnSectionTitle(state.countryTitle) }
    countries()
}
