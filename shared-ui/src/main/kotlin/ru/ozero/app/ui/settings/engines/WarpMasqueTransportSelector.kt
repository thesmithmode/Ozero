package ru.ozero.app.ui.settings.engines

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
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
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            FilterChip(
                selected = selected == WarpMasqueChoice.WARP,
                onClick = { onSelect(WarpMasqueChoice.WARP) },
                label = { Text(warpLabel) },
                modifier = Modifier.testTag("warp_transport_awg"),
            )
            FilterChip(
                selected = selected == WarpMasqueChoice.MASQUE,
                onClick = { onSelect(WarpMasqueChoice.MASQUE) },
                label = { Text(masqueLabel) },
                modifier = Modifier.testTag("warp_transport_masque"),
            )
        }
        if (applyVisible) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(
                    enabled = applyEnabled,
                    onClick = onApply,
                    modifier = Modifier.testTag("warp_transport_apply"),
                ) { Text(applyLabel) }
            }
        }
    }
}
