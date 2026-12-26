package ru.ozero.app.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import ru.ozero.app.ui.settings.engines.WarpEmptyActions
import ru.ozero.app.ui.settings.engines.WarpEmptyCard
import ru.ozero.app.ui.settings.engines.WarpMasqueChoice
import ru.ozero.app.ui.settings.engines.WarpMasqueTransportSelector
import ru.ozero.app.ui.theme.OzeroTheme

@Composable
internal fun WarpControlsComparisonFixture(selected: MutableState<WarpMasqueChoice>, onGenerate: () -> Unit) {
    OzeroTheme {
        Surface {
            Column(Modifier.size(360.dp, 300.dp).testTag("warp_shared_viewport")) {
                WarpMasqueTransportSelector(
                    selected = selected.value,
                    warpLabel = "AmneziaWG",
                    masqueLabel = "MASQUE",
                    applyLabel = "Apply",
                    applyVisible = true,
                    applyEnabled = true,
                    onSelect = { selected.value = it },
                    onApply = {},
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                )
                WarpEmptyCard("No profile", null) {
                    WarpEmptyActions("Generate", "Import", onGenerate, {})
                }
            }
        }
    }
}
