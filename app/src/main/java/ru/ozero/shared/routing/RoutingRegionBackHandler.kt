package ru.ozero.shared.routing

import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.runtime.Composable

@Composable
internal fun RoutingRegionBackHandler(enabled: Boolean, onBack: () -> Unit) {
    if (enabled && LocalOnBackPressedDispatcherOwner.current != null) {
        BackHandler(onBack = onBack)
    }
}
