package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import ru.ozero.shared.routingui.RoutingModeOption
import ru.ozero.shared.routingui.RoutingModePresentation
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
