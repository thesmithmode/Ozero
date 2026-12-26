package ru.ozero.app.ui.logs

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp

internal data class SharedLogsState<T>(
    val entries: List<T>,
    val components: List<LogFilterOption>,
    val selectedComponent: String,
    val levels: List<LogFilterOption>,
    val selectedLevel: String,
    val emptyLabel: String,
)

internal data class SharedLogsActions(
    val onComponent: (String) -> Unit,
    val onLevel: (String) -> Unit,
)

@Composable
internal fun <T> SharedLogsScreen(
    state: SharedLogsState<T>,
    actions: SharedLogsActions,
    colors: LogVisualColors,
    emptyColor: Color,
    key: (Int, T) -> Any,
    modifier: Modifier = Modifier,
    header: @Composable () -> Unit = {},
    footer: @Composable () -> Unit = {},
    row: @Composable (T) -> Unit,
) {
    val listState = rememberLazyListState()
    LaunchedEffect(state.entries.size) {
        if (state.entries.isNotEmpty()) listState.animateScrollToItem(state.entries.lastIndex)
    }
    Column(modifier.fillMaxSize()) {
        header()
        SharedLogFilterRow(
            items = state.components,
            selected = state.selectedComponent,
            colors = colors,
            onPick = actions.onComponent,
            modifier = Modifier.padding(vertical = 4.dp),
        )
        SharedLogFilterRow(
            items = state.levels,
            selected = state.selectedLevel,
            colors = colors,
            onPick = actions.onLevel,
            modifier = Modifier.padding(bottom = 6.dp),
            wrap = true,
        )
        SharedLogPanel(colors, Modifier.weight(1f).fillMaxWidth().padding(horizontal = 12.dp)) {
            if (state.entries.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        state.emptyLabel,
                        style = MaterialTheme.typography.bodySmall,
                        color = emptyColor,
                        fontFamily = FontFamily.Monospace,
                    )
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(1.dp),
                ) {
                    itemsIndexed(state.entries, key = key) { _, entry -> row(entry) }
                }
            }
        }
        footer()
    }
}
