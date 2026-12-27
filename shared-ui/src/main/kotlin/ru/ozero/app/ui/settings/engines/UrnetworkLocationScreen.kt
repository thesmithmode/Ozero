package ru.ozero.app.ui.settings.engines

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

/** The connected settings and location content shared by Android and Desktop. */
@Suppress("LongParameterList")
@Composable
fun UrnetworkReadyContent(
    balance: UrnetworkBalanceCardState,
    settings: UrnetworkSettingsState,
    actions: UrnetworkSettingsActions,
    header: UrnetworkLocationHeaderState,
    groups: List<UrnetworkLocationGroupState>,
    onQueryChange: (String) -> Unit,
    onSelectBest: () -> Unit,
    onSelectLocation: (String) -> Unit,
    modifier: Modifier = Modifier,
    listState: LazyListState = rememberLazyListState(),
    banner: Pair<String, String>? = null,
) {
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        state = listState,
        contentPadding = PaddingValues(horizontal = 16.dp),
    ) {
        banner?.let { (title, message) ->
            item("banner") { UrnetworkInsufficientBalanceBanner(title, message, Modifier.padding(top = 12.dp)) }
        }
        item("balance") { UrnetworkBalanceCard(balance, Modifier.padding(top = 12.dp)) }
        item("settings") {
            Column(Modifier.padding(top = 12.dp, bottom = 4.dp)) {
                UrnetworkSettingsCard(settings, actions)
                UrnetworkLocationHeader(header.copy(showBest = false), onQueryChange, onSelectBest)
            }
        }
        if (header.query.isEmpty()) {
            item("best") {
                UrnetworkLocationHeader(header.copy(showTitle = false, showSearch = false), onQueryChange, onSelectBest)
            }
        }
        urnetworkLocationGroups(groups, onSelectLocation)
    }
}

data class UrnetworkLocationRowState(
    val key: String,
    val name: String,
    val flag: String,
    val providerCount: Int,
    val selected: Boolean,
    val enabled: Boolean = true,
    val isStable: Boolean = true,
    val isStrongPrivacy: Boolean = false,
    val testTag: String? = null,
    val error: String? = null,
)

data class UrnetworkLocationGroupState(val title: String?, val rows: List<UrnetworkLocationRowState>)

fun LazyListScope.urnetworkLocationGroups(groups: List<UrnetworkLocationGroupState>, onSelect: (String) -> Unit) {
    groups.forEachIndexed { index, group ->
        if (group.rows.isNotEmpty()) {
            group.title?.let { title ->
                item("location-group-$index") {
                    androidx.compose.material3.Text(
                        text = title,
                        style = androidx.compose.material3.MaterialTheme.typography.titleSmall,
                        color = ru.ozero.app.ui.theme.OzeroPalette.Text2,
                        modifier = Modifier.padding(top = 16.dp, bottom = 4.dp),
                    )
                }
            }
            items(group.rows.size, key = { group.rows[it].key }) { rowIndex ->
                val row = group.rows[rowIndex]
                Column {
                    UrnetworkLocationListItem(
                        name = row.name, flag = row.flag, providerCount = row.providerCount,
                        selected = row.selected, enabled = row.enabled, isStable = row.isStable,
                        isStrongPrivacy = row.isStrongPrivacy,
                        modifier = row.testTag?.let { Modifier.testTag(it) } ?: Modifier,
                        onClick = { onSelect(row.key) },
                    )
                    row.error?.let {
                        androidx.compose.material3.Text(
                            it,
                            color = androidx.compose.material3.MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }
        }
    }
}

data class UrnetworkLocationHeaderState(
    val title: String,
    val searchHint: String,
    val showTitle: Boolean = true,
    val showSearch: Boolean = true,
    val query: String,
    val bestAvailable: String,
    val bestSelected: Boolean,
    val bestEnabled: Boolean = true,
    val showBest: Boolean = true,
    val bestTestTag: String? = null,
    val searchTestTag: String? = null,
    val next: String? = null,
    val current: String? = null,
    val status: String? = null,
    val statusIsError: Boolean = false,
    val saveError: String? = null,
)

@Composable
fun UrnetworkLocationHeader(
    state: UrnetworkLocationHeaderState,
    onQueryChange: (String) -> Unit,
    onSelectBest: () -> Unit,
) {
    Column {
        if (state.showTitle) UrnetworkLocationTitle(state.title)
        if (state.showSearch) {
            UrnetworkLocationSearch(
                query = state.query,
                hint = state.searchHint,
                onQueryChange = onQueryChange,
                modifier = state.searchTestTag?.let { Modifier.testTag(it) } ?: Modifier,
            )
        }
        state.next?.let { androidx.compose.material3.Text(it) }
        state.current?.let { androidx.compose.material3.Text(it) }
        if (state.showBest) {
            UrnetworkLocationListItem(
                name = state.bestAvailable, flag = "", providerCount = 0,
                selected = state.bestSelected, enabled = state.bestEnabled,
                modifier = state.bestTestTag?.let { Modifier.testTag(it) } ?: Modifier,
                onClick = onSelectBest,
            )
        }
        state.status?.let {
            if (state.statusIsError) {
                androidx.compose.material3.Text(it, color = androidx.compose.material3.MaterialTheme.colorScheme.error)
            } else {
                androidx.compose.material3.Text(it)
            }
        }
        state.saveError?.let {
            androidx.compose.material3.Text(it, color = androidx.compose.material3.MaterialTheme.colorScheme.error)
        }
    }
}
