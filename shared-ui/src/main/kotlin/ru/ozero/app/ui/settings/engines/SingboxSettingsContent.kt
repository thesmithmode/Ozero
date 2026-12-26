package ru.ozero.app.ui.settings.engines

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** Main Sing-box screen, shared by platform adapters for profiles and host actions. */
@Composable
fun SingboxSettingsContent(
    autoSelection: @Composable () -> Unit,
    chain: @Composable () -> Unit,
    groups: LazyListScope.() -> Unit,
    modifier: Modifier = Modifier,
    listState: LazyListState = rememberLazyListState(),
    contentPadding: PaddingValues = PaddingValues(0.dp),
    itemSpacing: Dp = 0.dp,
    leading: (@Composable () -> Unit)? = null,
    beforeGroups: LazyListScope.() -> Unit = {},
    afterGroups: LazyListScope.() -> Unit = {},
    trailing: (@Composable () -> Unit)? = null,
) {
    LazyColumn(
        modifier = modifier,
        state = listState,
        contentPadding = contentPadding,
        verticalArrangement = Arrangement.spacedBy(itemSpacing),
    ) {
        if (leading != null) item("leading") { leading() }
        item("auto-selection") { Column { autoSelection() } }
        item("chain") { Column { chain() } }
        beforeGroups()
        groups()
        afterGroups()
        if (trailing != null) item("trailing") { trailing() }
    }
}
