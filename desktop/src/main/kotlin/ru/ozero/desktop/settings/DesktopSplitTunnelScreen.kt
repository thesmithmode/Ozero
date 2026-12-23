package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import ru.ozero.shared.routingui.RoutingModeOption
import ru.ozero.shared.routingui.RoutingModePresentation
import ru.ozero.shared.routingui.SplitTunnelContent
import ru.ozero.shared.routingui.SplitTunnelContentLabels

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
    )
}
