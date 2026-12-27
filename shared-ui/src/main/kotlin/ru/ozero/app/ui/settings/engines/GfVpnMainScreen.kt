package ru.ozero.app.ui.settings.engines

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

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

/** Shared navigation and list structure for the main and advanced settings. */
@Composable
fun GfVpnSettingsContent(
    advanced: Boolean,
    modifier: Modifier = Modifier,
    listState: LazyListState? = null,
    header: LazyListScope.() -> Unit = {},
    main: LazyListScope.() -> Unit,
    advancedContent: LazyListScope.() -> Unit,
    advancedPage: (@Composable () -> Unit)? = null,
) {
    if (advanced && advancedPage != null) {
        advancedPage()
        return
    }
    LazyColumn(
        modifier = modifier,
        state = listState ?: rememberLazyListState(),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        header()
        if (advanced) advancedContent() else main()
    }
}
