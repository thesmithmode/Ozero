@file:Suppress("MatchingDeclarationName")

package ru.ozero.app.ui.settings.engines

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import ru.ozero.app.ui.theme.LocalOzeroMonospace
import ru.ozero.app.ui.theme.OzeroPalette
import ru.ozero.enginewarp.AwgPreset
import ru.ozero.enginewarp.AwgPresets
import ru.ozero.enginewarp.DnsPresets
import ru.ozero.enginewarp.EndpointPresets
import ru.ozero.enginewarp.WarpEditDraft

@Composable
internal fun WarpDnsPresetCard(
    draft: WarpEditDraft,
    title: String,
    onChange: (WarpEditDraft) -> Unit,
    color: Color = OzeroPalette.Bg1,
    role: Role? = null,
) {
    WarpPresetCard(title, "warp_dns_presets", color) {
        DnsPresets.ALL.forEach { preset ->
            val dns = preset.servers.joinToString(", ")
            WarpPresetOption(
                preset.name, dns, draft.dns == dns, "warp_dns_preset_${preset.id}", role ?: Role.RadioButton,
            ) {
                onChange(draft.copy(dns = dns))
            }
        }
    }
}

@Composable
internal fun WarpEndpointPresetCard(
    draft: WarpEditDraft,
    title: String,
    onChange: (WarpEditDraft) -> Unit,
    color: Color = OzeroPalette.Bg1,
    role: Role? = null,
) {
    WarpPresetCard(title, "warp_tweaks_endpoint", color) {
        EndpointPresets.ALL.forEach { preset ->
            WarpPresetOption(
                preset.name, preset.endpoint, draft.endpoint == preset.endpoint, "warp_tweaks_ep_${preset.id}",
                role ?: Role.RadioButton,
            ) { onChange(draft.copy(endpoint = preset.endpoint)) }
        }
    }
}

@Composable
internal fun WarpAwgPresetCard(
    draft: WarpEditDraft,
    title: String,
    onChange: (WarpEditDraft) -> Unit,
    color: Color = OzeroPalette.Bg1,
    role: Role? = null,
) {
    WarpPresetCard(title, "warp_tweaks_awg", color) {
        AwgPresets.CLICKABLE.forEach { preset ->
            val p = preset.params
            val selected = draft.jc == p.junkPacketCount.toString() &&
                draft.jmin == p.junkPacketMinSize.toString() &&
                draft.jmax == p.junkPacketMaxSize.toString()
            WarpPresetOption(
                preset.name,
                "Jc=${p.junkPacketCount} Jmin=${p.junkPacketMinSize} Jmax=${p.junkPacketMaxSize}",
                selected,
                "warp_tweaks_awg_${preset.id}",
                role,
            ) { onChange(applyWarpAwgPreset(draft, preset)) }
        }
    }
}

internal fun applyWarpAwgPreset(draft: WarpEditDraft, preset: AwgPreset): WarpEditDraft {
    val p = preset.params
    return draft.copy(
        jc = p.junkPacketCount.toString(), jmin = p.junkPacketMinSize.toString(),
        jmax = p.junkPacketMaxSize.toString(), s1 = p.initPacketJunkSize.toString(),
        s2 = p.responsePacketJunkSize.toString(), h1 = p.initPacketMagicHeader.toString(),
        h2 = p.responsePacketMagicHeader.toString(), h3 = p.cookieReplyMagicHeader.toString(),
        h4 = p.transportMagicHeader.toString(),
    )
}

@Composable
private fun WarpPresetCard(title: String, tag: String, color: Color, content: @Composable () -> Unit) {
    Card(modifier = Modifier.fillMaxWidth().testTag(tag), colors = CardDefaults.cardColors(containerColor = color)) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
            content()
        }
    }
}

@Composable
private fun WarpPresetOption(
    name: String,
    detail: String,
    selected: Boolean,
    tag: String,
    role: Role?,
    onClick: () -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth()
            .selectable(selected = selected, role = role, onClick = onClick)
            .testTag(tag)
            .radioChoiceSemantics("$name\n$detail", selected, role),
    ) {
        RadioButton(selected = selected, onClick = null, modifier = Modifier.minimumInteractiveComponentSize())
        Column(modifier = Modifier.weight(1f)) {
            Text(text = name, style = MaterialTheme.typography.bodyMedium)
            Text(
                text = detail,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontFamily = LocalOzeroMonospace.current,
            )
        }
    }
}
