package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import ru.ozero.desktop.OzeroDesktopPalette
import ru.ozero.shared.routingui.RoutingModeOption
import ru.ozero.shared.routingui.RoutingModePresentation
import ru.ozero.shared.routingui.RoutingPlatformField
import ru.ozero.shared.routingui.SplitTunnelContent
import ru.ozero.shared.routingui.SplitTunnelContentLabels

internal enum class DesktopSplitTunnelOption(
    val preference: DesktopSplitTunnelMode?,
    val option: RoutingModeOption,
) {
    All(
        DesktopSplitTunnelMode.ALL,
        RoutingModeOption(
            "all",
            "Все приложения",
            "Системный трафик направляется через VPN.",
        ),
    ),
    BypassLan(
        DesktopSplitTunnelMode.BYPASS_LAN,
        RoutingModeOption(
            "bypass_lan",
            "Обход локальной сети",
            "Трафик к локальным и специальным адресам идёт напрямую; публичный трафик — через VPN.",
        ),
    ),
    Allowlist(
        null,
        RoutingModeOption(
            "allowlist",
            "Только выбранные приложения",
            "Разрешённые приложения идут через VPN.",
            enabled = false,
        ),
    ),
    Blocklist(
        null,
        RoutingModeOption(
            "blocklist",
            "Все, кроме выбранных приложений",
            "Выбранные приложения обходят VPN.",
            enabled = false,
        ),
    ),
}

internal object DesktopSplitTunnelSupport {
    val modes = DesktopSplitTunnelOption.entries
    val apiBlocker =
        "Per-app routing требует маркировки процессов на Linux и правил Windows Filtering Platform " +
            "для каждого tunnel backend."
}

@Composable
internal fun DesktopSplitTunnelScreen(
    selectedMode: DesktopSplitTunnelMode,
    onModeChange: (DesktopSplitTunnelMode) -> Unit,
    error: String? = null,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = "Режимы разделения трафика",
            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
            color = OzeroDesktopPalette.Text,
        )
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        SplitTunnelContent(
            options = DesktopSplitTunnelSupport.modes.map { it.option },
            selectedModeId = DesktopSplitTunnelSupport.modes
                .firstOrNull { it.preference == selectedMode }?.option?.id.orEmpty(),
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
                DesktopSplitTunnelSupport.modes.firstOrNull { it.option.id == id }
                    ?.preference?.let(onModeChange)
            },
            onQueryChange = {},
            onToggleApp = { _, _ -> },
            modePresentation = RoutingModePresentation.Cards,
            platformFields = desktopRoutingFields(),
        )
        Text(
            DesktopSplitTunnelSupport.apiBlocker,
            style = MaterialTheme.typography.bodySmall,
            color = OzeroDesktopPalette.Text2,
        )
    }
}

private fun desktopRoutingFields(): List<RoutingPlatformField> = listOf(
    RoutingPlatformField(
        id = "process_path",
        label = "Путь процесса",
        value = "",
        description = "Фильтрация приложений по исполняемому файлу.",
        enabled = false,
    ),
    RoutingPlatformField(
        id = "domain",
        label = "Домен или суффикс",
        value = "",
        description = "Маршрутизация доменных имён через DNS и sniffing.",
        enabled = false,
    ),
    RoutingPlatformField(
        id = "ip_cidr",
        label = "IP или CIDR",
        value = "",
        description = "Маршрутизация IPv4 и IPv6 сетей.",
        enabled = false,
    ),
)
