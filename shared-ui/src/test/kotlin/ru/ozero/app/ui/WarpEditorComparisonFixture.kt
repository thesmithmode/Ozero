package ru.ozero.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import ru.ozero.app.ui.settings.engines.WarpEditorFields
import ru.ozero.app.ui.settings.engines.WarpEditorLabels
import ru.ozero.app.ui.settings.engines.WarpEditorPresentation
import ru.ozero.app.ui.theme.OzeroPalette
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.enginewarp.WarpEditDraft

@Composable
internal fun WarpEditorComparisonFixture(draft: MutableState<WarpEditDraft>, desktop: Boolean) {
    val presentation = WarpEditorPresentation(
        labels = WarpEditorLabels(
            name = "Название",
            sectionInterface = "Interface",
            fieldPrivateKey = "PrivateKey",
            fieldPublicKey = "PublicKey",
            fieldAddressV4 = "Address (IPv4)",
            fieldAddressV6 = "Address (IPv6)",
            fieldMtu = "MTU",
            fieldDns = "DNS (через запятую)",
            tweaksEndpointSection = "Конечная точка",
            sectionPeer = "Peer",
            fieldEndpoint = "Endpoint",
            fieldPeerPublicKey = "PublicKey (Peer)",
            fieldKeepalive = "PersistentKeepalive",
            tweaksAwgSection = "Параметры AmneziaWG",
            sectionAwg = "AmneziaWG",
        ),
        color = OzeroPalette.Bg1,
        role = if (desktop) Role.RadioButton else null,
        maskPrivateKey = desktop,
        endpointNote = if (desktop) {
            "На ПК нельзя выбрать отдельный DNS для адреса узла. Поле DNS выше относится к туннелю."
        } else {
            null
        },
    )
    OzeroTheme {
        Surface {
            Column(
                Modifier.size(360.dp, 640.dp).testTag("warp_editor_360")
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                WarpEditorFields(draft.value, presentation) { draft.value = it }
            }
        }
    }
}
