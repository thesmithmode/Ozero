package ru.ozero.app.ui.settings.engines

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

enum class WarpMasqueChoice { WARP, MASQUE }

const val WARP_MASQUE_TRANSPORT_LABEL = "MASQUE"

@OptIn(ExperimentalMaterial3Api::class)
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
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            SegmentedButton(
                selected = selected == WarpMasqueChoice.WARP,
                onClick = { onSelect(WarpMasqueChoice.WARP) },
                shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2),
                modifier = Modifier.testTag("warp_transport_awg"),
            ) { Text(warpLabel) }
            SegmentedButton(
                selected = selected == WarpMasqueChoice.MASQUE,
                onClick = { onSelect(WarpMasqueChoice.MASQUE) },
                shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2),
                modifier = Modifier.testTag("warp_transport_masque"),
            ) { Text(masqueLabel) }
        }
        if (applyVisible) {
            Button(
                enabled = applyEnabled,
                onClick = onApply,
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp).testTag("warp_transport_apply"),
            ) { Text(applyLabel) }
        }
    }
}
