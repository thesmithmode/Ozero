package ru.ozero.app.ui.settings.engines

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import ru.ozero.app.ui.theme.LocalCountryFlagFont
import ru.ozero.app.ui.theme.OzeroPalette

data class UrnetworkModeLabels(
    val title: String,
    val choices: List<Pair<String, String>>,
    val hint: String,
    val fixedIp: String,
    val enhancedAnonymization: String,
)

/** The Android mode section with platform-owned labels and callbacks. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun UrnetworkModeSection(
    selected: String,
    fixedIp: Boolean,
    allowDirect: Boolean,
    labels: UrnetworkModeLabels,
    onSelect: (String) -> Unit,
    onToggleFixedIp: (Boolean) -> Unit,
    onToggleAllowDirect: (Boolean) -> Unit,
    enabled: Boolean = true,
    modeTestTagPrefix: String? = null,
    switchTagsOnControl: Boolean = false,
) {
    Column {
        Text(labels.title.uppercase(), style = MaterialTheme.typography.labelSmall, color = OzeroPalette.Text3)
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(top = 8.dp)) {
            labels.choices.forEachIndexed { index, (mode, label) ->
                val tag = modeTestTagPrefix?.let { Modifier.testTag(it + mode) } ?: Modifier
                SegmentedButton(
                    selected = mode == selected,
                    onClick = { onSelect(mode) },
                    enabled = enabled,
                    shape = SegmentedButtonDefaults.itemShape(index, labels.choices.size),
                    modifier = tag,
                ) { Text(label) }
            }
        }
        Text(
            labels.hint,
            style = MaterialTheme.typography.bodySmall,
            color = OzeroPalette.Text3,
            modifier = Modifier.padding(top = 6.dp),
        )
        UrnetworkToggleRow(
            labels.fixedIp, fixedIp, enabled, "urnetwork_toggle_fixed_ip", switchTagsOnControl, onToggleFixedIp,
        )
        UrnetworkToggleRow(
            labels.enhancedAnonymization, !allowDirect, enabled, "urnetwork_toggle_enhanced_anonymization",
            switchTagsOnControl, { onToggleAllowDirect(!it) },
        )
    }
}

@Composable
private fun UrnetworkToggleRow(
    label: String,
    checked: Boolean,
    enabled: Boolean,
    tag: String,
    tagControl: Boolean,
    onChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
            .then(if (tagControl) Modifier else Modifier.testTag(tag)),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = OzeroPalette.Text,
            modifier = Modifier.weight(1f).padding(end = 12.dp),
        )
        Switch(
            checked = checked,
            onCheckedChange = onChange,
            enabled = enabled,
            modifier = (if (tagControl) Modifier.testTag(tag) else Modifier).semantics { contentDescription = label },
        )
    }
}

/** Android's selectable region row; data and availability remain platform-owned. */
@Composable
fun UrnetworkLocationRow(
    name: String,
    flag: String,
    providerCount: Int,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    isStable: Boolean = true,
    isStrongPrivacy: Boolean = false,
) {
    Row(
        modifier = modifier.fillMaxWidth()
            .selectable(selected = selected, enabled = enabled, onClick = onClick, role = Role.RadioButton)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null, enabled = enabled)
        if (flag.isNotEmpty()) {
            Text(
                flag, modifier = Modifier.padding(end = 8.dp), style = MaterialTheme.typography.bodyLarge,
                fontFamily = LocalCountryFlagFont.current,
            )
        }
        Text(name, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
        if (!isStable) {
            Text("☁️", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(start = 4.dp))
        }
        if (isStrongPrivacy) {
            Text("🕶️", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(start = 4.dp))
        }
        if (providerCount > 0) {
            Text(
                "$providerCount", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(start = 4.dp),
            )
        }
    }
}

/** An Android location row with its list separator; selection remains platform-owned. */
@Composable
fun UrnetworkLocationListItem(
    name: String,
    flag: String,
    providerCount: Int,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    isStable: Boolean = true,
    isStrongPrivacy: Boolean = false,
) {
    Column {
        UrnetworkLocationRow(
            name = name,
            flag = flag,
            providerCount = providerCount,
            selected = selected,
            onClick = onClick,
            modifier = modifier,
            enabled = enabled,
            isStable = isStable,
            isStrongPrivacy = isStrongPrivacy,
        )
        HorizontalDivider(color = OzeroPalette.Line)
    }
}

/** Search field extracted from the Android location picker. */
@Composable
fun UrnetworkLocationSearch(
    query: String,
    hint: String,
    onQueryChange: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    OutlinedTextField(
        value = query,
        onValueChange = onQueryChange,
        modifier = modifier.fillMaxWidth(),
        placeholder = { Text(hint) },
        leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
        trailingIcon = {
            if (query.isNotEmpty()) {
                IconButton(onClick = { onQueryChange("") }) {
                    Icon(Icons.Filled.Clear, contentDescription = null)
                }
            }
        },
        singleLine = true,
    )
}

/** The Android settings card, shared without changing either platform's actions. */
@Composable
fun UrnetworkSettingsFrame(content: @Composable () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
        colors = CardDefaults.cardColors(containerColor = OzeroPalette.Bg1),
    ) {
        Column(modifier = Modifier.padding(16.dp)) { content() }
    }
}

@Composable
fun UrnetworkSectionDivider() {
    HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp), color = OzeroPalette.Line)
}

@Composable
fun UrnetworkCheckIpRow(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    Row(
        modifier = modifier.fillMaxWidth().clickable(enabled = enabled, onClick = onClick).padding(vertical = 8.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = OzeroPalette.Text)
        Text("›", style = MaterialTheme.typography.bodyLarge, color = OzeroPalette.Text3)
    }
}

@Composable
fun UrnetworkLocationTitle(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleSmall,
        color = OzeroPalette.Text2,
        modifier = Modifier.padding(top = 20.dp, bottom = 4.dp),
    )
}

@Composable
fun UrnetworkConnectFirstCard(message: String) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = OzeroPalette.Bg1),
    ) {
        Text(
            text = message,
            style = MaterialTheme.typography.bodyMedium,
            color = OzeroPalette.Text2,
            modifier = Modifier.padding(16.dp),
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun UrnetworkProvideNetworkSection(
    title: String,
    modeTitle: String,
    description: String?,
    choices: List<Pair<String, String>>,
    selected: String,
    onSelect: (String) -> Unit,
) {
    Text(title.uppercase(), style = MaterialTheme.typography.labelSmall, color = OzeroPalette.Text3)
    Text(modeTitle.uppercase(), style = MaterialTheme.typography.labelSmall, color = OzeroPalette.Text3)
    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth().padding(top = 8.dp).height(IntrinsicSize.Min)) {
        choices.forEachIndexed { index, (value, label) ->
            SegmentedButton(
                modifier = Modifier.fillMaxHeight(),
                selected = value == selected,
                onClick = { onSelect(value) },
                shape = SegmentedButtonDefaults.itemShape(index = index, count = choices.size),
            ) {
                Text(label)
            }
        }
    }
    description?.let {
        Text(
            text = it,
            style = MaterialTheme.typography.bodySmall,
            color = OzeroPalette.Text3,
            modifier = Modifier.padding(top = 6.dp),
        )
    }
    UrnetworkSectionDivider()
}
