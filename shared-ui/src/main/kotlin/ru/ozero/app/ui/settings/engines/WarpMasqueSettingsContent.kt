package ru.ozero.app.ui.settings.engines

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue

/** Shared transport draft and the two platform-specific profile bodies. */
@Composable
fun WarpMasqueSettingsContent(
    savedChoice: WarpMasqueChoice,
    applyLabel: String,
    applyAllowed: Boolean,
    onApply: (WarpMasqueChoice) -> Unit,
    controlsSuffix: @Composable () -> Unit = {},
    warp: @Composable (controls: @Composable () -> Unit) -> Unit,
    masque: @Composable (controls: @Composable () -> Unit) -> Unit,
) {
    var selected by rememberSaveable(savedChoice) { mutableStateOf(savedChoice) }
    val controls: @Composable () -> Unit = {
        WarpMasqueTransportSelector(
            selected = selected,
            warpLabel = "WARP",
            masqueLabel = WARP_MASQUE_TRANSPORT_LABEL,
            applyLabel = applyLabel,
            applyVisible = true,
            applyEnabled = applyAllowed && savedChoice != selected,
            onSelect = { selected = it },
            onApply = { onApply(selected) },
        )
        controlsSuffix()
    }
    if (selected == WarpMasqueChoice.MASQUE) masque(controls) else warp(controls)
}
