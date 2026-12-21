package ru.ozero.desktop.settings

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import ru.ozero.desktop.OzeroDesktopPalette
import ru.ozero.desktop.vpn.routing.DesktopRoutingMatchMode
import ru.ozero.shared.routingui.RoutingEngineOption
import ru.ozero.shared.routingui.RoutingModeOption
import ru.ozero.shared.routingui.RoutingModePresentation
import ru.ozero.shared.routingui.RoutingPolicyEditorContent
import ru.ozero.shared.routingui.RoutingPolicyEditorLabels
import ru.ozero.shared.routingui.RoutingPolicyModel
import ru.ozero.shared.routingui.SplitTunnelContent
import ru.ozero.shared.routingui.SplitTunnelContentLabels
import ru.ozero.shared.routingui.SplitTunnelContentTags

internal const val DESKTOP_SPLIT_TUNNEL_SCROLL_TAG = "desktop_split_tunnel_scroll"

internal enum class DesktopSplitTunnelOption(
    val preference: DesktopSplitTunnelMode,
    val option: RoutingModeOption,
) {
    All(
        DesktopSplitTunnelMode.ALL,
        RoutingModeOption(
            "all",
            "Все приложения",
            "Правила действуют для всех приложений. " +
                "Если совпадений нет, используется маршрут по умолчанию.",
        ),
    ),
    BypassLan(
        DesktopSplitTunnelMode.BYPASS_LAN,
        RoutingModeOption(
            "bypass_lan",
            "Обход локальной сети",
            "Локальные и специальные адреса обходят туннель. " +
                "Для остальных действуют правила и маршрут по умолчанию.",
        ),
    ),
}

internal object DesktopSplitTunnelSupport {
    val modes = DesktopSplitTunnelOption.entries
    val options = modes.map { it.option }
    private val byMode = modes.associate { it.preference to it.option }
    private val byId = modes.associate { it.option.id to it.preference }

    fun optionFor(mode: DesktopSplitTunnelMode) = byMode.getValue(mode)
    fun modeFor(id: String) = byId[id]
}

@Composable
internal fun DesktopSplitTunnelScreen(
    selectedMode: DesktopSplitTunnelMode,
    onModeChange: (DesktopSplitTunnelMode) -> Unit,
    routingPolicy: RoutingPolicyModel,
    routingMatchModes: Map<String, DesktopRoutingMatchMode>,
    availableEngineIds: List<String>,
    routingPolicyError: String?,
    onRoutingPolicyChange: (RoutingPolicyModel) -> Unit,
    onRoutingMatchModesChange: (Map<String, DesktopRoutingMatchMode>) -> Unit,
    onImportRoutingPolicy: (String) -> Unit,
    onExportRoutingPolicy: (RoutingPolicyModel) -> Unit,
    error: String? = null,
    modifier: Modifier = Modifier,
    scrollState: ScrollState = rememberScrollState(),
) {
    Column(
        modifier = modifier.fillMaxSize()
            .verticalScroll(scrollState)
            .testTag(DESKTOP_SPLIT_TUNNEL_SCROLL_TAG),
    ) {
        error?.let {
            Text(
                text = it,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                color = MaterialTheme.colorScheme.error,
            )
        }
        DesktopSplitTunnelModeSelector(selectedMode, onModeChange)
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            routingPolicyError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            Text(
                desktopString("desktop_route_groups_hint"),
                style = MaterialTheme.typography.bodySmall,
                color = OzeroDesktopPalette.Text2,
            )
            Text(
                desktopString("desktop_route_logic"),
                style = MaterialTheme.typography.bodySmall,
                color = OzeroDesktopPalette.Text2,
            )
            routingPolicy.rules.forEach { rule ->
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = "${rule.id}:",
                        modifier = Modifier.weight(1f).padding(top = 12.dp),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    TextButton(onClick = {
                        onRoutingMatchModesChange(routingMatchModes + (rule.id to DesktopRoutingMatchMode.ALL))
                    }) {
                        Text(
                            "AND",
                            fontWeight = if (routingMatchModes[rule.id] != DesktopRoutingMatchMode.ANY) {
                                FontWeight.Bold
                            } else {
                                FontWeight.Normal
                            },
                        )
                    }
                    TextButton(onClick = {
                        onRoutingMatchModesChange(routingMatchModes + (rule.id to DesktopRoutingMatchMode.ANY))
                    }) {
                        Text(
                            "OR",
                            fontWeight = if (routingMatchModes[rule.id] == DesktopRoutingMatchMode.ANY) {
                                FontWeight.Bold
                            } else {
                                FontWeight.Normal
                            },
                        )
                    }
                }
            }
            Text(
                desktopString("desktop_route_linux"),
                style = MaterialTheme.typography.bodySmall,
                color = OzeroDesktopPalette.Text2,
            )
            RoutingPolicyEditorContent(
                modifier = Modifier.fillMaxWidth().heightIn(min = 220.dp, max = 420.dp),
                policy = routingPolicy,
                engineOptions = routingEngineOptions(availableEngineIds),
                labels = RoutingPolicyEditorLabels(
                    title = "Группы маршрутизации",
                    defaultAction = "Итоговое действие (final)",
                    priority = "Приоритет",
                    enabled = "Включено",
                    processNames = "Имена процессов, по одному в строке",
                    processPaths = "Пути процессов, по одному в строке",
                    domains = "Домены, по одному в строке",
                    domainSuffixes = "Суффиксы доменов, по одному в строке",
                    ipCidrs = "IP-адреса или CIDR, по одному в строке",
                    engine = "Движок",
                    direct = "Напрямую",
                    block = "Блокировать",
                    activeEngine = "Активный движок",
                    addRule = "Добавить правило",
                    removeRule = "Удалить",
                    noRules = "Правил маршрутизации пока нет",
                    import = "Импортировать",
                    export = "Экспортировать",
                    importJsonHint = "Вставьте JSON политики маршрутизации",
                    applyImport = "Применить импорт",
                ),
                onPolicyChange = onRoutingPolicyChange,
                onImportJson = onImportRoutingPolicy,
                onExport = onExportRoutingPolicy,
            )
            Text(
                desktopString("desktop_route_apply"),
                style = MaterialTheme.typography.bodySmall,
                color = OzeroDesktopPalette.Text2,
            )
        }
    }
}

/** «Все приложения» / «Обход локальной сети» selector with the selected mode's description. */
@Composable
internal fun DesktopSplitTunnelModeSelector(
    selectedMode: DesktopSplitTunnelMode,
    onModeChange: (DesktopSplitTunnelMode) -> Unit,
) {
    val selected = DesktopSplitTunnelSupport.optionFor(selectedMode)
    SplitTunnelContent(
        modifier = Modifier.fillMaxWidth(),
        options = DesktopSplitTunnelSupport.options.map { option ->
            when (option.id) {
                "all" -> option.copy(
                    label = desktopString("settings_split_mode_all"),
                    description = desktopString("desktop_route_all_hint"),
                )
                else -> option.copy(
                    label = if (LocalDesktopLanguageTag.current == "ru") {
                        "Обход локальной сети"
                    } else {
                        desktopString("settings_split_mode_bypass_lan")
                    },
                    description = desktopString("desktop_route_lan_hint"),
                )
            }
        },
        selectedModeId = selected.id,
        query = "",
        apps = emptyList(),
        selectedCount = 0,
        editable = true,
        labels = SplitTunnelContentLabels(
            search = "Поиск приложений",
            noApps = "Приложения не найдены",
            systemApp = "Системное приложение",
            disabled = "",
            unavailable = "Недоступно без поддержки маршрутизации",
            selected = "Выбрано",
            available = "Доступно",
            unavailableMode = "Недоступно на ПК",
        ),
        onModeChange = { id ->
            DesktopSplitTunnelSupport.modeFor(id)?.let(onModeChange)
        },
        onQueryChange = {},
        onToggleApp = { _, _ -> },
        modePresentation = RoutingModePresentation.Segmented,
        showSelectedModeDescription = false,
    )
    Text(
        text = desktopString(if (selected.id == "all") "desktop_route_all_hint" else "desktop_route_lan_hint"),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 32.dp)
            .testTag(SplitTunnelContentTags.MODE_DESCRIPTION),
        style = MaterialTheme.typography.bodyLarge,
        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f),
        textAlign = TextAlign.Center,
    )
}

private fun routingEngineOptions(availableEngineIds: List<String>): List<RoutingEngineOption> =
    availableEngineIds.distinct().map { id ->
        RoutingEngineOption(
            id,
            when (id) {
                "singbox" -> "Sing-box"
                "opera" -> "Opera"
                "masque" -> "MASQUE"
                "masterdns" -> "MasterDNS"
                "warp" -> "WARP"
                "fptn" -> "FPTN"
                "urnetwork" -> "URnetwork"
                "byedpi-singbox" -> "ByeDPI → Sing-box"
                else -> id
            },
        )
    }
