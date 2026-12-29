package ru.ozero.shared.routing

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import ru.ozero.shared.routingui.DnsProvider
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction

data class RoutingPolicyDefaultOptions(
    val engines: List<String>,
    val directAllowed: Boolean,
    val actionLabel: (RoutingGroupAction) -> String,
    val labels: RoutingPolicyDefaultLabels,
    val onFinalAction: (RoutingGroupAction) -> Unit,
    val onDnsProvider: (DnsProvider) -> Unit,
    val onPrivateDirect: (Boolean) -> Unit,
    val actionModifier: (RoutingGroupAction) -> Modifier = { Modifier },
    val privateModifier: Modifier = Modifier,
    val transports: Map<String, String> = emptyMap(),
)

data class RoutingPolicyPresetOptions(
    val labels: RoutingPolicyPresetLabels,
    val russiaEnabled: Boolean,
    val rejectChanged: Boolean,
    val onApply: (Boolean) -> String?,
    val dismissWhenDisabled: Boolean = false,
    val enabled: Boolean = true,
)

data class RoutingPolicyGroupActions(
    val onToggle: (RoutingGroup, Boolean) -> Unit,
    val onMove: (RoutingGroup, Int) -> Unit,
    val onRemove: (RoutingGroup) -> Boolean,
    val onSave: (RoutingGroupDraft, Boolean) -> Unit,
)

data class RoutingPolicyScreenSlots(
    val header: @Composable () -> Unit = {},
    val preview: @Composable () -> Unit = {},
    val afterPresetButtons: @Composable () -> Unit = {},
    val footer: @Composable () -> Unit = {},
    val platformFields: @Composable (RoutingGroupDraft, (RoutingGroupDraft) -> Unit) -> Unit,
)

/** Owns the policy layout and group editor; platform slots supply system-specific controls. */
@Composable
fun RoutingPolicyScreen(
    config: RoutingConfig?,
    enabled: Boolean,
    editor: RoutingPolicyDraftState,
    defaults: RoutingPolicyDefaultOptions,
    presets: RoutingPolicyPresetOptions,
    groups: RoutingPolicyGroupOptions,
    actions: RoutingPolicyGroupActions,
    nameFieldModifier: Modifier,
    modifier: Modifier = Modifier,
    visible: Boolean = true,
    slots: RoutingPolicyScreenSlots,
) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        slots.header()
        if (visible && config != null) {
            RoutingPolicyDefaultSection(
                config = config,
                engines = defaults.engines,
                directAllowed = defaults.directAllowed,
                actionLabel = defaults.actionLabel,
                labels = defaults.labels,
                onFinalAction = defaults.onFinalAction,
                onDnsProvider = defaults.onDnsProvider,
                onPrivateDirect = defaults.onPrivateDirect,
                enabled = enabled,
                actionModifier = defaults.actionModifier,
                privateModifier = defaults.privateModifier,
                transports = defaults.transports,
                languageTag = groups.languageTag,
            )
            slots.preview()
        }
        RoutingPolicyPresets(
            config = config,
            enabled = enabled && presets.enabled,
            russiaEnabled = presets.russiaEnabled,
            rejectChanged = presets.rejectChanged,
            labels = presets.labels,
            onApply = presets.onApply,
            visible = visible,
            dismissWhenDisabled = presets.dismissWhenDisabled,
            afterButtons = slots.afterPresetButtons,
        )
        if (visible && config != null) {
            RoutingPolicyGroups(
                config = config,
                enabled = enabled,
                editor = editor,
                options = groups,
                nameFieldModifier = nameFieldModifier,
                onToggle = actions.onToggle,
                onMove = actions.onMove,
                onRemove = actions.onRemove,
                onSave = actions.onSave,
                platformFields = slots.platformFields,
            )
        }
        slots.footer()
    }
}
