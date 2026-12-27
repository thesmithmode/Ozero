package ru.ozero.app.ui.settings.engines

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

enum class WarpMasqueChoice { WARP, MASQUE }

const val WARP_MASQUE_TRANSPORT_LABEL = "MASQUE"

@Composable
fun WarpMasqueTransportSelector(
    selected: WarpMasqueChoice,
    warpLabel: String,
    masqueLabel: String,
    applyLabel: String,
    applyVisible: Boolean,
    applyEnabled: Boolean,
    onSelect: (WarpMasqueChoice) -> Unit,
    onApply: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).testTag("warp_transport"),
    ) {
        ByeDpiModeSelector(
            title = null,
            simple = warpLabel,
            command = masqueLabel,
            useUiMode = selected == WarpMasqueChoice.WARP,
            onChange = { onSelect(if (it) WarpMasqueChoice.WARP else WarpMasqueChoice.MASQUE) },
            firstModifier = Modifier.testTag("warp_transport_awg"),
            secondModifier = Modifier.testTag("warp_transport_masque"),
            rowModifier = Modifier,
        )
        if (applyVisible) {
            Button(
                enabled = applyEnabled,
                onClick = onApply,
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp).testTag("warp_transport_apply"),
            ) { Text(applyLabel) }
        }
    }
}
