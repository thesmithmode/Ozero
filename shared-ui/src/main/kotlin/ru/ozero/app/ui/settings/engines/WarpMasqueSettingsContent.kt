package ru.ozero.app.ui.settings.engines

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

internal data class WarpTransportState(
    val selected: WarpMasqueChoice,
    val applyLabel: String,
    val applyEnabled: Boolean,
    val onSelect: (WarpMasqueChoice) -> Unit,
    val onApply: () -> Unit,
    val error: String?,
)

@Composable
internal fun WarpTransportHeader(state: WarpTransportState?) {
    if (state == null) return
    WarpMasqueTransportSelector(
        selected = state.selected,
        warpLabel = "WARP",
        masqueLabel = WARP_MASQUE_TRANSPORT_LABEL,
        applyLabel = state.applyLabel,
        applyVisible = true,
        applyEnabled = state.applyEnabled,
        onSelect = state.onSelect,
        onApply = state.onApply,
    )
    state.error?.let {
        Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(horizontal = 16.dp))
    }
}

@Composable
internal fun WarpMasqueSettingsContent(
    savedChoice: WarpMasqueChoice,
    applyLabel: String,
    applyAllowed: Boolean,
    onApply: (WarpMasqueChoice) -> Unit,
    warp: WarpProfileState,
    masque: MasqueProfileState,
    saveError: String? = null,
) {
    var selected by rememberSaveable(savedChoice) { mutableStateOf(savedChoice) }
    val transport = WarpTransportState(
        selected = selected,
        applyLabel = applyLabel,
        applyEnabled = applyAllowed && savedChoice != selected,
        onSelect = { selected = it },
        onApply = { onApply(selected) },
        error = saveError,
    )
    if (selected == WarpMasqueChoice.MASQUE) {
        MasqueScreenContent(masque, transport)
    } else {
        WarpProfileScreen(warp, transport)
    }
}
