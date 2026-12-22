package ru.ozero.shared.routing

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupOps
import ru.ozero.shared.routingui.RoutingGroupSources

/** Identical, synthetic policy and controls for comparing platform rendering in CI. */
fun routingComparisonConfig(): RoutingConfig = RoutingConfig(
    groups = (1..8).map {
        RoutingGroup(
            "group$it", "Длинное название группы $it", true, RoutingGroupAction.Direct,
            RoutingGroupSources(domains = listOf("example.org")),
        )
    },
)

@Composable
fun RoutingComparisonFixture(config: RoutingConfig, onChange: (RoutingConfig) -> Unit) {
    MaterialTheme(colorScheme = lightColorScheme()) {
        Column(
            Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)
                .verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            RoutingPolicyDefaults(
                config = config,
                engines = emptyList(),
                directAllowed = true,
                actionLabel = ::defaultRoutingActionLabel,
                privateLabel = "Прямой доступ к локальным сетям",
                onFinalAction = { onChange(config.copy(finalAction = it)) },
                onDnsProvider = { onChange(config.copy(dnsProvider = it)) },
                onPrivateDirect = { onChange(config.copy(privateDirect = it)) },
            )
            RoutingGroupList(config.groups) { item ->
                val group = item.group
                RoutingGroupRow(
                    name = group.name,
                    priority = "Приоритет ${item.index + 1}",
                    summary = if (item.showDetails) defaultRoutingActionLabel(group.action) else "",
                    enabled = group.enabled,
                    canMoveUp = item.canMoveUp,
                    canMoveDown = item.canMoveDown,
                    editable = true,
                    canEnable = !group.sources.isEmpty(),
                    onToggle = { onChange(RoutingGroupOps.setEnabled(config, group.id, it)) },
                    onMove = { onChange(RoutingGroupOps.move(config, group.id, it)) },
                    onEdit = {},
                    onRemove = { onChange(RoutingGroupOps.remove(config, group.id)) },
                    modifier = Modifier.testTag("comparison_group_${group.id}"),
                )
            }
        }
    }
}
