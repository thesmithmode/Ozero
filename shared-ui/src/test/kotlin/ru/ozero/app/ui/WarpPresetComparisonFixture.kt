package ru.ozero.app.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import ru.ozero.app.ui.settings.engines.WarpAwgPresetCard
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.enginewarp.WarpConfig
import ru.ozero.enginewarp.WarpEditDraft
import ru.ozero.enginewarp.draftFromConfig

internal fun warpPresetComparisonDraft(): WarpEditDraft = draftFromConfig(
    WarpConfig(
        privateKey = "fixture", peerPublicKey = "fixture", peerEndpoint = "192.0.2.1:2408",
        interfaceAddressV4 = "10.64.0.2/32", interfaceAddressV6 = "",
    ),
)

@Composable
internal fun WarpPresetComparisonFixture(draft: MutableState<WarpEditDraft>) {
    OzeroTheme {
        Surface {
            Column(Modifier.size(360.dp, 430.dp).testTag("warp_presets_360").padding(16.dp)) {
                WarpAwgPresetCard(draft.value, "Параметры AmneziaWG", { draft.value = it })
            }
        }
    }
}
