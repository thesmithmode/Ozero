package ru.ozero.desktop.vpn.windows

import java.util.UUID
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard.FilterSpec

// WFP exposes ports and protocol only at transport. Install both filters in the same dynamic transaction.
internal fun scopedFlowFilters(transport: FilterSpec): List<FilterSpec> = with(WindowsEgressGuard) {
    require(transport.action == FWP_ACTION_PERMIT && transport.flags == FWPM_FILTER_FLAG_CLEAR_ACTION_RIGHT)
    val packetLayer = when (transport.layer) {
        layerTransportOutboundV4 -> layerOutboundV4
        layerTransportOutboundV6 -> layerOutboundV6
        else -> throw IllegalArgumentException("Expected outbound transport layer")
    }
    val packetFields = listOf(conditionLocalInterface, conditionLocalAddress, conditionRemoteAddress)
    val required = packetFields + listOf(conditionLocalPort, conditionRemotePort, conditionProtocol)
    require(transport.conditions.size == required.size)
    require(transport.conditions.all { it.matchType == FWP_MATCH_EQUAL })
    require(required.all { field -> transport.conditions.any { it.fieldKey === field } })
    val packet = transport.copy(
        key = UUID.randomUUID(),
        layer = packetLayer,
        flags = 0,
        conditions = transport.conditions.filter { condition -> packetFields.any { it === condition.fieldKey } },
    )
    listOf(transport, packet)
}
