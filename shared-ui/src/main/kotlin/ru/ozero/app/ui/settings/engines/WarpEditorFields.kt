@file:Suppress("MatchingDeclarationName")

package ru.ozero.app.ui.settings.engines

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import ru.ozero.enginewarp.WarpEditDraft

internal data class WarpEditorLabels(
    val name: String,
    val sectionInterface: String,
    val fieldPrivateKey: String,
    val fieldPublicKey: String,
    val fieldAddressV4: String,
    val fieldAddressV6: String,
    val fieldMtu: String,
    val fieldDns: String,
    val tweaksEndpointSection: String,
    val sectionPeer: String,
    val fieldEndpoint: String,
    val fieldPeerPublicKey: String,
    val fieldKeepalive: String,
    val tweaksAwgSection: String,
    val sectionAwg: String,
)

internal data class WarpEditorPresentation(
    val labels: WarpEditorLabels,
    val color: Color,
    val role: Role? = null,
    val maskPrivateKey: Boolean = false,
    val endpointNote: String? = null,
)

@Composable
internal fun WarpEditorFields(
    draft: WarpEditDraft,
    presentation: WarpEditorPresentation,
    onDraftChange: (WarpEditDraft) -> Unit,
) {
    WarpTextField(
        label = presentation.labels.name,
        value = draft.name,
        onValueChange = { onDraftChange(draft.copy(name = it)) },
        tag = "warp_edit_name",
    )
    WarpInterfaceSection(draft, onDraftChange, presentation)
    WarpPeerSection(draft, onDraftChange, presentation)
    WarpAwgSection(draft, onDraftChange, presentation)
}

@Composable
private fun WarpInterfaceSection(
    draft: WarpEditDraft,
    onDraftChange: (WarpEditDraft) -> Unit,
    presentation: WarpEditorPresentation,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = presentation.color),
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = presentation.labels.sectionInterface,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
            )
            WarpTextField(
                label = presentation.labels.fieldPrivateKey,
                value = draft.privateKey,
                onValueChange = { onDraftChange(draft.copy(privateKey = it)) },
                tag = "warp_edit_priv",
                mask = presentation.maskPrivateKey,
            )
            WarpTextField(
                label = presentation.labels.fieldPublicKey,
                value = draft.publicKey,
                onValueChange = { onDraftChange(draft.copy(publicKey = it)) },
                tag = "warp_edit_pub",
            )
            WarpTextField(
                label = presentation.labels.fieldAddressV4,
                value = draft.addressV4,
                onValueChange = { onDraftChange(draft.copy(addressV4 = it)) },
                tag = "warp_edit_addr4",
            )
            WarpTextField(
                label = presentation.labels.fieldAddressV6,
                value = draft.addressV6,
                onValueChange = { onDraftChange(draft.copy(addressV6 = it)) },
                tag = "warp_edit_addr6",
            )
            WarpTextField(
                label = presentation.labels.fieldMtu,
                value = draft.mtu,
                onValueChange = { onDraftChange(draft.copy(mtu = it)) },
                keyboardType = KeyboardType.Number,
                tag = "warp_edit_mtu",
            )
        }
    }
    WarpDnsPresetCard(draft, presentation.labels.fieldDns, onDraftChange, presentation.color, presentation.role)
    WarpTextField(
        label = presentation.labels.fieldDns,
        value = draft.dns,
        onValueChange = { onDraftChange(draft.copy(dns = it)) },
        tag = "warp_edit_dns",
    )
}

@Composable
private fun WarpPeerSection(
    draft: WarpEditDraft,
    onDraftChange: (WarpEditDraft) -> Unit,
    presentation: WarpEditorPresentation,
) {
    WarpEndpointPresetCard(
        draft, presentation.labels.tweaksEndpointSection, onDraftChange, presentation.color, presentation.role,
    )
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = presentation.color),
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = presentation.labels.sectionPeer,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
            )
            WarpTextField(
                label = presentation.labels.fieldEndpoint,
                value = draft.endpoint,
                onValueChange = { onDraftChange(draft.copy(endpoint = it)) },
                tag = "warp_edit_endpoint",
            )
            presentation.endpointNote?.let { note ->
                Text(note, style = MaterialTheme.typography.bodySmall)
            }
            WarpTextField(
                label = presentation.labels.fieldPeerPublicKey,
                value = draft.peerPublicKey,
                onValueChange = { onDraftChange(draft.copy(peerPublicKey = it)) },
                tag = "warp_edit_peer_pub",
            )
            WarpTextField(
                label = presentation.labels.fieldKeepalive,
                value = draft.keepalive,
                onValueChange = { onDraftChange(draft.copy(keepalive = it)) },
                keyboardType = KeyboardType.Number,
                tag = "warp_edit_keepalive",
            )
        }
    }
}

@Composable
private fun WarpAwgSection(
    draft: WarpEditDraft,
    onDraftChange: (WarpEditDraft) -> Unit,
    presentation: WarpEditorPresentation,
) {
    WarpAwgPresetCard(
        draft, presentation.labels.tweaksAwgSection, onDraftChange, presentation.color, presentation.role,
    )
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = presentation.color),
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = presentation.labels.sectionAwg,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
            )
            WarpTextField(
                label = "Jc", value = draft.jc,
                onValueChange = { onDraftChange(draft.copy(jc = it)) },
                keyboardType = KeyboardType.Number, tag = "warp_edit_jc",
            )
            WarpTextField(
                label = "Jmin", value = draft.jmin,
                onValueChange = { onDraftChange(draft.copy(jmin = it)) },
                keyboardType = KeyboardType.Number, tag = "warp_edit_jmin",
            )
            WarpTextField(
                label = "Jmax", value = draft.jmax,
                onValueChange = { onDraftChange(draft.copy(jmax = it)) },
                keyboardType = KeyboardType.Number, tag = "warp_edit_jmax",
            )
            WarpTextField(
                label = "S1", value = draft.s1,
                onValueChange = { onDraftChange(draft.copy(s1 = it)) },
                keyboardType = KeyboardType.Number, tag = "warp_edit_s1",
            )
            WarpTextField(
                label = "S2", value = draft.s2,
                onValueChange = { onDraftChange(draft.copy(s2 = it)) },
                keyboardType = KeyboardType.Number, tag = "warp_edit_s2",
            )
            WarpTextField(
                label = "H1", value = draft.h1,
                onValueChange = { onDraftChange(draft.copy(h1 = it)) },
                keyboardType = KeyboardType.Number, tag = "warp_edit_h1",
            )
            WarpTextField(
                label = "H2", value = draft.h2,
                onValueChange = { onDraftChange(draft.copy(h2 = it)) },
                keyboardType = KeyboardType.Number, tag = "warp_edit_h2",
            )
            WarpTextField(
                label = "H3", value = draft.h3,
                onValueChange = { onDraftChange(draft.copy(h3 = it)) },
                keyboardType = KeyboardType.Number, tag = "warp_edit_h3",
            )
            WarpTextField(
                label = "H4", value = draft.h4,
                onValueChange = { onDraftChange(draft.copy(h4 = it)) },
                keyboardType = KeyboardType.Number, tag = "warp_edit_h4",
            )
        }
    }
}

@Composable
private fun WarpTextField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    keyboardType: KeyboardType = KeyboardType.Text,
    tag: String = "",
    mask: Boolean = false,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
        visualTransformation = if (mask) PasswordVisualTransformation() else VisualTransformation.None,
        modifier = Modifier.fillMaxWidth().testTag(tag),
    )
}
