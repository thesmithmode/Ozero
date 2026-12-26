package ru.ozero.app.ui.settings.engines

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
internal fun SingboxAdvancedContent(
    modifier: Modifier = Modifier,
    sort: @Composable () -> Unit,
    dns: @Composable () -> Unit,
    probeTimeout: @Composable () -> Unit,
    actions: @Composable () -> Unit,
    subscriptions: @Composable () -> Unit,
) {
    Column(modifier.padding(horizontal = 16.dp).verticalScroll(rememberScrollState())) {
        Spacer(Modifier.height(8.dp))
        sort()
        SingboxAdvancedDivider()
        dns()
        SingboxAdvancedDivider()
        probeTimeout()
        SingboxAdvancedDivider()
        actions()
        SingboxAdvancedDivider()
        subscriptions()
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun SingboxAdvancedDivider() {
    Spacer(Modifier.height(16.dp))
    HorizontalDivider()
    Spacer(Modifier.height(16.dp))
}
