package ru.ozero.desktop.vpn.windows

import java.util.UUID
import ru.ozero.desktop.vpn.routing.RouteInputs
import ru.ozero.desktop.vpn.windows.WindowsWfpAddressConditions.remoteNetworkCondition
import ru.ozero.desktop.vpn.windows.WindowsWfpConditions.interfaceCondition
import ru.ozero.desktop.vpn.windows.WindowsWfpConditions.loopbackCondition
import ru.ozero.desktop.vpn.windows.WindowsWfpConditions.remoteAddressCondition
import ru.ozero.desktop.vpn.windows.WindowsWfpConditions.protocolCondition
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard.BypassEndpoint
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard.FilterSpec
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard.WarpTelegramEndpoint

internal fun WindowsEgressGuard.buildPolicyFilters(
    tunnelInterfaceIndex: Int,
    permittedEgressInterfaceIndices: List<Int>,
    bypassEndpoints: List<BypassEndpoint>,
    protectedNetworks: List<String>,
    warpTelegramEndpoints: List<WarpTelegramEndpoint>,
    luidFor: (Int) -> Long,
): List<FilterSpec> {
    val tunnelLuid = luidFor(tunnelInterfaceIndex)
    val filters = mutableListOf<FilterSpec>()
    addTunnelPermits(filters, tunnelLuid, permittedEgressInterfaceIndices, luidFor)
    addWarpBlocks(filters, warpTelegramEndpoints, luidFor)
    addUpstreamPermits(filters, bypassEndpoints, luidFor)
    if (protectedNetworks.isEmpty()) {
        addFullTunnelBlocks(filters, tunnelLuid)
    } else {
        addProtectedNetworkBlocks(filters, tunnelLuid, protectedNetworks)
    }
    return filters
}

private fun WindowsEgressGuard.addTunnelPermits(
    filters: MutableList<FilterSpec>,
    tunnelLuid: Long,
    permittedEgressInterfaceIndices: List<Int>,
    luidFor: (Int) -> Long,
) {
    for (family in listOf(4, 6)) {
        val layer = if (family == 4) layerOutboundV4 else layerOutboundV6
        val transportLayer = if (family == 4) layerTransportOutboundV4 else layerTransportOutboundV6
        filters += FilterSpec(
            UUID.randomUUID(),
            layer,
            "permit tunnel IPv$family",
            FWP_ACTION_PERMIT,
            FWP_UINT8,
            WEIGHT_GENERAL_PERMIT,
            FWPM_FILTER_FLAG_PERSISTENT,
            listOf(interfaceCondition(tunnelLuid, FWP_MATCH_EQUAL)),
        )
        permittedEgressInterfaceIndices.forEach { interfaceIndex ->
            filters += FilterSpec(
                UUID.randomUUID(),
                layer,
                "permit bridge egress interface $interfaceIndex IPv$family",
                FWP_ACTION_PERMIT,
                FWP_UINT8,
                WEIGHT_GENERAL_PERMIT,
                FWPM_FILTER_FLAG_PERSISTENT,
                listOf(interfaceCondition(luidFor(interfaceIndex), FWP_MATCH_EQUAL)),
            )
        }
        filters += FilterSpec(
            UUID.randomUUID(),
            layer,
            "permit loopback IPv$family",
            FWP_ACTION_PERMIT,
            FWP_UINT8,
            WEIGHT_GENERAL_PERMIT,
            FWPM_FILTER_FLAG_PERSISTENT,
            listOf(loopbackCondition(FWP_MATCH_FLAGS_ALL_SET)),
        )
        filters += FilterSpec(
            UUID.randomUUID(),
            transportLayer,
            "permit tunnel TCP/UDP IPv$family",
            FWP_ACTION_PERMIT,
            FWP_UINT8,
            WEIGHT_GENERAL_PERMIT,
            FWPM_FILTER_FLAG_PERSISTENT,
            listOf(interfaceCondition(tunnelLuid, FWP_MATCH_EQUAL)),
        )
        permittedEgressInterfaceIndices.forEach { interfaceIndex ->
            filters += FilterSpec(
                UUID.randomUUID(),
                transportLayer,
                "permit bridge TCP/UDP egress interface $interfaceIndex IPv$family",
                FWP_ACTION_PERMIT,
                FWP_UINT8,
                WEIGHT_GENERAL_PERMIT,
                FWPM_FILTER_FLAG_PERSISTENT,
                listOf(interfaceCondition(luidFor(interfaceIndex), FWP_MATCH_EQUAL)),
            )
        }
        filters += FilterSpec(
            UUID.randomUUID(),
            transportLayer,
            "permit TCP/UDP loopback IPv$family",
            FWP_ACTION_PERMIT,
            FWP_UINT8,
            WEIGHT_GENERAL_PERMIT,
            FWPM_FILTER_FLAG_PERSISTENT,
            listOf(loopbackCondition(FWP_MATCH_FLAGS_ALL_SET)),
        )
    }
}

private fun WindowsEgressGuard.addWarpBlocks(
    filters: MutableList<FilterSpec>,
    warpTelegramEndpoints: List<WarpTelegramEndpoint>,
    luidFor: (Int) -> Long,
) {
    warpTelegramEndpoints.forEach { endpoint ->
        val address = RouteInputs.ip(endpoint.address)
        filters += FilterSpec(
            UUID.randomUUID(),
            layerTransportOutboundV4,
            "block unleased WARP scoped TCP on interface ${endpoint.interfaceIndex}",
            FWP_ACTION_BLOCK,
            FWP_UINT8,
            WEIGHT_TELEGRAM_BLOCK,
            FWPM_FILTER_FLAG_PERSISTENT or FWPM_FILTER_FLAG_CLEAR_ACTION_RIGHT,
            listOf(
                interfaceCondition(luidFor(endpoint.interfaceIndex), FWP_MATCH_EQUAL),
                remoteAddressCondition(address.literal),
                protocolCondition(IPPROTO_TCP, FWP_MATCH_EQUAL),
            ),
        )
    }
}

private fun WindowsEgressGuard.addUpstreamPermits(
    filters: MutableList<FilterSpec>,
    bypassEndpoints: List<BypassEndpoint>,
    luidFor: (Int) -> Long,
) {
    for (endpoint in bypassEndpoints) {
        val address = RouteInputs.ip(endpoint.address)
        val layer = if (address.family == 4) layerOutboundV4 else layerOutboundV6
        filters += FilterSpec(
            UUID.randomUUID(),
            layer,
            "permit upstream ${address.literal} on interface ${endpoint.interfaceIndex}",
            FWP_ACTION_PERMIT,
            FWP_UINT8,
            WEIGHT_GENERAL_PERMIT,
            FWPM_FILTER_FLAG_PERSISTENT,
            listOf(
                interfaceCondition(luidFor(endpoint.interfaceIndex), FWP_MATCH_EQUAL),
                remoteAddressCondition(address.literal),
            ),
        )
        filters += FilterSpec(
            UUID.randomUUID(),
            if (address.family == 4) layerTransportOutboundV4 else layerTransportOutboundV6,
            "permit upstream TCP/UDP ${address.literal} on interface ${endpoint.interfaceIndex}",
            FWP_ACTION_PERMIT,
            FWP_UINT8,
            WEIGHT_GENERAL_PERMIT,
            FWPM_FILTER_FLAG_PERSISTENT,
            listOf(
                interfaceCondition(luidFor(endpoint.interfaceIndex), FWP_MATCH_EQUAL),
                remoteAddressCondition(address.literal),
            ),
        )
    }
}

private fun WindowsEgressGuard.addFullTunnelBlocks(filters: MutableList<FilterSpec>, tunnelLuid: Long) {
    for (family in listOf(4, 6)) {
        val layer = if (family == 4) layerOutboundV4 else layerOutboundV6
        filters += FilterSpec(
            UUID.randomUUID(),
            layer,
            "block non-tunnel IPv$family egress",
            FWP_ACTION_BLOCK,
            FWP_UINT8,
            1,
            FWPM_FILTER_FLAG_PERSISTENT or FWPM_FILTER_FLAG_CLEAR_ACTION_RIGHT,
            listOf(
                interfaceCondition(tunnelLuid, FWP_MATCH_NOT_EQUAL),
                loopbackCondition(FWP_MATCH_FLAGS_NONE_SET),
                protocolCondition(IPPROTO_TCP, FWP_MATCH_NOT_EQUAL),
                protocolCondition(IPPROTO_UDP, FWP_MATCH_NOT_EQUAL),
            ),
        )
        filters += FilterSpec(
            UUID.randomUUID(),
            if (family == 4) layerTransportOutboundV4 else layerTransportOutboundV6,
            "block non-tunnel TCP/UDP IPv$family egress",
            FWP_ACTION_BLOCK,
            FWP_UINT8,
            1,
            FWPM_FILTER_FLAG_PERSISTENT or FWPM_FILTER_FLAG_CLEAR_ACTION_RIGHT,
            listOf(
                interfaceCondition(tunnelLuid, FWP_MATCH_NOT_EQUAL),
                loopbackCondition(FWP_MATCH_FLAGS_NONE_SET),
            ),
        )
    }
}

private fun WindowsEgressGuard.addProtectedNetworkBlocks(
    filters: MutableList<FilterSpec>,
    tunnelLuid: Long,
    protectedNetworks: List<String>,
) {
    protectedNetworks.forEach { prefix ->
        val network = RouteInputs.network(prefix)
        val layer = if (network.address.family == 4) layerOutboundV4 else layerOutboundV6
        val transportLayer = if (network.address.family == 4) {
            layerTransportOutboundV4
        } else {
            layerTransportOutboundV6
        }
        filters += FilterSpec(
            UUID.randomUUID(),
            layer,
            "block routed network ${network.prefix} outside tunnel",
            FWP_ACTION_BLOCK,
            FWP_UINT8,
            1,
            FWPM_FILTER_FLAG_PERSISTENT or FWPM_FILTER_FLAG_CLEAR_ACTION_RIGHT,
            listOf(
                interfaceCondition(tunnelLuid, FWP_MATCH_NOT_EQUAL),
                loopbackCondition(FWP_MATCH_FLAGS_NONE_SET),
                remoteNetworkCondition(network.prefix),
                protocolCondition(IPPROTO_TCP, FWP_MATCH_NOT_EQUAL),
                protocolCondition(IPPROTO_UDP, FWP_MATCH_NOT_EQUAL),
            ),
        )
        filters += FilterSpec(
            UUID.randomUUID(),
            transportLayer,
            "block routed TCP/UDP network ${network.prefix} outside tunnel",
            FWP_ACTION_BLOCK,
            FWP_UINT8,
            1,
            FWPM_FILTER_FLAG_PERSISTENT or FWPM_FILTER_FLAG_CLEAR_ACTION_RIGHT,
            listOf(
                interfaceCondition(tunnelLuid, FWP_MATCH_NOT_EQUAL),
                loopbackCondition(FWP_MATCH_FLAGS_NONE_SET),
                remoteNetworkCondition(network.prefix),
            ),
        )
    }
}

internal fun WindowsEgressGuard.buildTransferPolicyFilters(): List<FilterSpec> = buildList {
    for (family in listOf(4, 6)) {
        val networkLayer = if (family == 4) layerOutboundV4 else layerOutboundV6
        val transportLayer = if (family == 4) layerTransportOutboundV4 else layerTransportOutboundV6
        for (layer in listOf(networkLayer, transportLayer)) {
            add(
                FilterSpec(
                    UUID.randomUUID(), layer, "transfer permit loopback IPv$family", FWP_ACTION_PERMIT,
                    FWP_UINT8, WEIGHT_GENERAL_PERMIT, FWPM_FILTER_FLAG_PERSISTENT,
                    listOf(loopbackCondition(FWP_MATCH_FLAGS_ALL_SET)),
                ),
            )
        }
        add(
            FilterSpec(
                UUID.randomUUID(), networkLayer, "transfer block non-loopback IPv$family", FWP_ACTION_BLOCK,
                FWP_UINT8, 1, FWPM_FILTER_FLAG_PERSISTENT or FWPM_FILTER_FLAG_CLEAR_ACTION_RIGHT,
                listOf(
                    loopbackCondition(FWP_MATCH_FLAGS_NONE_SET),
                    protocolCondition(IPPROTO_TCP, FWP_MATCH_NOT_EQUAL),
                    protocolCondition(IPPROTO_UDP, FWP_MATCH_NOT_EQUAL),
                ),
            ),
        )
        add(
            FilterSpec(
                UUID.randomUUID(), transportLayer, "transfer block non-loopback TCP/UDP IPv$family",
                FWP_ACTION_BLOCK, FWP_UINT8, 1,
                FWPM_FILTER_FLAG_PERSISTENT or FWPM_FILTER_FLAG_CLEAR_ACTION_RIGHT,
                listOf(loopbackCondition(FWP_MATCH_FLAGS_NONE_SET)),
            ),
        )
    }
}
