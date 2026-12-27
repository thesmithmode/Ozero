package ru.ozero.app.ui.settings.engines

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/** Shared location screen; platform adapters supply service data and host actions. */
@Composable
fun UrnetworkLocationScreen(
    balance: @Composable () -> Unit,
    settings: @Composable () -> Unit,
    locations: LazyListScope.() -> Unit,
    modifier: Modifier = Modifier,
    listState: LazyListState = rememberLazyListState(),
    contentPadding: PaddingValues = PaddingValues(0.dp),
    before: LazyListScope.() -> Unit = {},
    after: LazyListScope.() -> Unit = {},
    disconnected: (@Composable () -> Unit)? = null,
    scrollDisconnected: Boolean = true,
) {
    if (disconnected != null && !scrollDisconnected) {
        Box(modifier.fillMaxSize(), propagateMinConstraints = true) { disconnected() }
        return
    }
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        state = listState,
        contentPadding = contentPadding,
        verticalArrangement = Arrangement.spacedBy(0.dp),
    ) {
        before()
        if (disconnected == null) {
            item("balance") { balance() }
            item("settings") { Column { settings() } }
        } else {
            item("disconnected") { disconnected() }
        }
        locations()
        after()
    }
}
