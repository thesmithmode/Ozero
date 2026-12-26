package ru.ozero.app.ui.settings.engines

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import ru.ozero.commonnet.CountryFlag

/** Preserve the empty flag for absent or invalid country codes on both platforms. */
internal fun fptnCountryFlag(code: String?): String {
    val normalized = code?.trim()?.uppercase().orEmpty()
    return if (normalized.length == 2 && normalized.all { it in 'A'..'Z' }) {
        CountryFlag.emoji(normalized)
    } else {
        ""
    }
}

internal data class FptnServerChoice(
    val key: Any,
    val label: String,
    val flag: String,
    val selected: Boolean,
    val tag: String,
    val detail: String? = null,
    val onSelect: () -> Unit,
)

@Composable
internal fun FptnServersCard(
    hasToken: Boolean,
    title: String,
    currentLabel: String,
    onOpen: (() -> Unit)?,
) {
    FptnCard(testTag = "fptn_server_list", onClick = onOpen.takeIf { hasToken }) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            FptnCardHeader(Icons.Filled.LocationOn, title, Modifier.weight(1f))
            if (hasToken) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Text(
            text = currentLabel,
            style = MaterialTheme.typography.bodySmall,
            color = if (hasToken) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
            modifier = Modifier.padding(top = 4.dp).testTag("fptn_no_token"),
        )
    }
}

@Composable
internal fun FptnServerChoices(
    autoLabel: String,
    autoSelected: Boolean,
    onAutoSelect: (() -> Unit)?,
    servers: List<FptnServerChoice>,
) {
    Column(Modifier.fillMaxWidth().heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
        if (onAutoSelect != null) {
            FptnServerRow(autoLabel, "", autoSelected, "fptn_server_auto", onClick = onAutoSelect)
        }
        servers.forEach { server ->
            key(server.key) {
                FptnServerRow(
                    label = server.label,
                    flag = server.flag,
                    selected = server.selected,
                    tag = server.tag,
                    detail = server.detail,
                    onClick = server.onSelect,
                )
            }
        }
    }
}

@Composable
internal fun FptnServerRow(
    label: String,
    flag: String,
    selected: Boolean,
    tag: String,
    detail: String? = null,
    onClick: () -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth()
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 4.dp)
            .testTag(tag),
    ) {
        RadioButton(selected = selected, onClick = null)
        if (flag.isNotEmpty()) {
            Spacer(modifier = Modifier.width(8.dp))
            Text(text = flag, style = MaterialTheme.typography.bodyLarge)
        }
        if (detail == null) {
            Text(text = label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(start = 8.dp))
        } else {
            Column(Modifier.weight(1f).padding(start = 8.dp)) {
                Text(label, style = MaterialTheme.typography.bodyMedium)
                Text(
                    detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
