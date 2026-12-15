package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

/**
 * One «WARP» entry, two Cloudflare transports underneath: WireGuard/AmneziaWG (engine WARP) and
 * HTTP/3 MASQUE (engine MASQUE). The engines stay separate; only the presentation is shared.
 */
enum class DesktopWarpTransport(val engine: DesktopEngineOption, val label: String, val testTag: String) {
    WIREGUARD(DesktopEngineOption.WARP, "WireGuard / AmneziaWG", "warp_transport_wireguard"),
    MASQUE(DesktopEngineOption.MASQUE, "MASQUE", "warp_transport_masque"),
    ;

    companion object {
        val ENGINE_IDS: Set<String> = entries.mapTo(linkedSetOf()) { it.engine.name }

        fun ofEngine(engineId: String?): DesktopWarpTransport? = entries.firstOrNull { it.engine.name == engineId }
    }
}

const val DESKTOP_WARP_TRANSPORT_HINT =
    "Один WARP — два способа подключения к Cloudflare. Если WARP выбран вручную, " +
        "подключение идёт через транспорт, выбранный здесь."

/** Manual engine after a transport switch: only a manually chosen WARP follows the toggle. */
fun desktopWarpTransportManualEngine(current: String?, transport: DesktopWarpTransport): String? =
    if (current in DesktopWarpTransport.ENGINE_IDS) transport.engine.name else current

@Composable
fun DesktopWarpTransportToggle(
    selected: DesktopWarpTransport,
    onSelect: (DesktopWarpTransport) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp).testTag("warp_transport"),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            DesktopWarpTransport.entries.forEach { transport ->
                val isSelected = transport == selected
                FilterChip(
                    selected = isSelected,
                    onClick = { if (!isSelected) onSelect(transport) },
                    label = { Text(transport.label) },
                    modifier = Modifier.testTag(transport.testTag).semantics {
                        role = Role.RadioButton
                        this.selected = isSelected
                    },
                )
            }
        }
        Text(
            DESKTOP_WARP_TRANSPORT_HINT,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
