package ru.ozero.shared.routing

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RuleSetCatalog

/** Presentation only. Indices always refer to the unfiltered policy order. */
data class RoutingGroupListItem(
    val group: RoutingGroup,
    val index: Int,
    val showDetails: Boolean,
    val canMoveUp: Boolean,
    val canMoveDown: Boolean,
)

data class RoutingGroupListVisibility(
    val knownIds: Set<String>,
    val query: String = "",
    val expanded: Set<String> = emptySet(),
) {
    fun withGroups(groups: List<RoutingGroup>): RoutingGroupListVisibility {
        val ids = groups.map { it.id }.toSet()
        val added = ids - knownIds
        return copy(
            knownIds = ids,
            query = if (added.isNotEmpty()) "" else query,
            expanded = (expanded + added) intersect ids,
        )
    }
}

object RoutingGroupListProjection {
    fun items(groups: List<RoutingGroup>, query: String, expanded: Set<String>): List<RoutingGroupListItem> {
        val search = query.trim()
        val filtering = search.isNotEmpty()
        return groups.mapIndexedNotNull { index, group ->
            if (filtering && searchable(group).none { it.contains(search, ignoreCase = true) }) {
                null
            } else {
                RoutingGroupListItem(
                    group = group,
                    index = index,
                    showDetails = group.enabled || group.id in expanded || filtering,
                    canMoveUp = !filtering && index > 0,
                    canMoveDown = !filtering && index < groups.lastIndex,
                )
            }
        }
    }

    private fun searchable(group: RoutingGroup): List<String> = with(group.sources) {
        listOf(group.id, group.name) + domains + domainSuffixes + domainKeywords + domainRegexes + ipCidrs +
            processNames + processPaths + ruleSets + ruleSets.mapNotNull { RuleSetCatalog.find(it)?.title } +
            remoteRuleSets.flatMap { listOf(it.id, it.url) } +
            ports.map(Int::toString) + portRanges + networks.map { it.singboxName } +
            protocols + userIds.map(Int::toString)
    }
}

/** Filtering and expansion never modify the saved policy. */
@Composable
fun RoutingGroupList(
    groups: List<RoutingGroup>,
    row: @Composable (RoutingGroupListItem) -> Unit,
) {
    var visibility by remember {
        mutableStateOf(RoutingGroupListVisibility(knownIds = groups.map { it.id }.toSet()))
    }
    LaunchedEffect(groups) {
        visibility = visibility.withGroups(groups)
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            "Проверка идёт сверху вниз. Первое совпавшее правило задаёт маршрут.",
            style = MaterialTheme.typography.bodySmall,
        )
        OutlinedTextField(
            value = visibility.query,
            onValueChange = { visibility = visibility.copy(query = it) },
            label = { Text("Поиск групп правил") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        if (visibility.query.isNotBlank()) {
            Text(
                "При поиске перемещение недоступно. Очистите поиск для изменения приоритета.",
                style = MaterialTheme.typography.bodySmall,
            )
            TextButton(onClick = { visibility = visibility.copy(query = "") }) { Text("Очистить поиск") }
        }
        val items = RoutingGroupListProjection.items(groups, visibility.query, visibility.expanded)
        if (items.isEmpty() && visibility.query.isNotBlank()) {
            Text("Группы не найдены", style = MaterialTheme.typography.bodySmall)
        }
        items.forEach { item ->
            key(item.group.id) {
                Column {
                    row(item)
                    if (!item.group.enabled && visibility.query.isBlank()) {
                        TextButton(
                            onClick = {
                                val expanded = if (item.group.id in visibility.expanded) {
                                    visibility.expanded - item.group.id
                                } else {
                                    visibility.expanded + item.group.id
                                }
                                visibility = visibility.copy(expanded = expanded)
                            },
                        ) {
                            Text(if (item.showDetails) "Свернуть подробности" else "Показать подробности")
                        }
                    }
                }
            }
        }
    }
}
