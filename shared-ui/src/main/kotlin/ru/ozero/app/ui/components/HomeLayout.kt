package ru.ozero.app.ui.components

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

fun isCompactHomeLayout(width: Dp, height: Dp, fontScale: Float): Boolean =
    width < 360.dp || height < 720.dp || fontScale > 1f

/** Android's compact home: a scrollable body above a permanently accessible dock. */
@Composable
fun CompactHomeLayout(
    scrollState: ScrollState,
    body: @Composable ColumnScope.() -> Unit,
    dock: @Composable () -> Unit,
) {
    Column(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(scrollState)
                .padding(top = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
            content = body,
        )
        dock()
    }
}

/** Android's regular-height home, including the bottom dock and its 8 dp inset. */
@Composable
fun RegularHomeLayout(
    status: @Composable () -> Unit,
    power: @Composable () -> Unit,
    controls: @Composable ColumnScope.() -> Unit,
    dock: @Composable () -> Unit,
    controlsDockGap: @Composable () -> Unit = {},
) {
    Column(
        modifier = Modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Spacer(modifier = Modifier.height(16.dp))
        status()
        power()
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
                content = controls,
            )
            Box(Modifier.fillMaxWidth().height(8.dp), contentAlignment = Alignment.Center) {
                controlsDockGap()
            }
            dock()
            Spacer(modifier = Modifier.height(16.dp))
        }
    }
}
