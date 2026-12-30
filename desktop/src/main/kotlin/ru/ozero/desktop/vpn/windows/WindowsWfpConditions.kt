package ru.ozero.desktop.vpn.windows

import com.sun.jna.Memory
import com.sun.jna.NativeLibrary
import com.sun.jna.Pointer
import java.nio.ByteBuffer
import java.util.UUID
import ru.ozero.desktop.engines.warp.isScopedWarpTargetAddress
import ru.ozero.desktop.vpn.routing.RouteInputs
import ru.ozero.desktop.vpn.windows.WindowsWfpNative.Guid
import ru.ozero.desktop.vpn.windows.WindowsWfpNative.ConditionUnion
import ru.ozero.desktop.vpn.windows.WindowsWfpNative.V4AddressMask
import ru.ozero.desktop.vpn.windows.WindowsWfpNative.V6AddressMask
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard.UnderlayFlow
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard.DirectFlow
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard.WarpTelegramFlow
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard.FilterSpec
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard.ConditionSpec
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard.FWP_UINT8
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard.FWP_UINT16
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard.FWP_UINT32
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard.FWP_UINT64
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard.FWP_V4_ADDR_MASK
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard.FWP_V6_ADDR_MASK
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard.FWP_MATCH_EQUAL
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard.FWP_ACTION_PERMIT
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard.FWP_CONDITION_FLAG_IS_LOOPBACK
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard.WEIGHT_SCOPED_PERMIT
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard.FWPM_FILTER_FLAG_CLEAR_ACTION_RIGHT
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard.IPPROTO_TCP
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard.layerTransportOutboundV4
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard.layerTransportOutboundV6
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard.conditionLocalInterface
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard.conditionLocalAddress
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard.conditionRemoteAddress
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard.conditionProtocol
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard.conditionLocalPort
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard.conditionRemotePort
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard.conditionFlags
import ru.ozero.desktop.vpn.windows.WindowsWfpAddressConditions.addressCondition
import ru.ozero.desktop.vpn.windows.WindowsWfpAddressConditions.localAddressCondition
import ru.ozero.desktop.vpn.windows.WindowsWfpConditionValues.ipv4HostOrder
import ru.ozero.desktop.vpn.windows.WindowsWfpConditionValues.pointerValue
import ru.ozero.desktop.vpn.windows.WindowsWfpConditionValues.uint16Value
import ru.ozero.desktop.vpn.windows.WindowsWfpConditionValues.uint32Value
import ru.ozero.desktop.vpn.windows.WindowsWfpConditionValues.uint8Value

internal object WindowsWfpConditions {
    internal fun interfaceLuid(interfaceIndex: Int): Long =
        resolveInterfaceLuid(interfaceIndex) { JnaWindowsLibrary(NativeLibrary.getInstance("iphlpapi")) }

    internal fun resolveInterfaceLuid(interfaceIndex: Int, load: () -> WindowsLibraryCalls): Long {
        require(interfaceIndex > 0) { "Invalid network interface index" }
        val library = try {
            load()
        } catch (failure: Throwable) {
            throw WindowsEgressGuardException("Could not load iphlpapi.dll", failure)
        }
        val luidMemory = Memory(java.lang.Long.BYTES.toLong())
        luidMemory.clear()
        val status = library.int("ConvertInterfaceIndexToLuid", interfaceIndex, luidMemory)
        if (status != 0) throw WindowsEgressGuardException("ConvertInterfaceIndexToLuid failed with status $status")
        val luid = luidMemory.getLong(0L)
        if (luid == 0L) throw WindowsEgressGuardException("Windows returned an empty interface LUID")
        return luid
    }

    internal fun interfaceCondition(luid: Long, matchType: Int): ConditionSpec {
        val valueMemory = Memory(java.lang.Long.BYTES.toLong()).also { it.setLong(0L, luid) }
        return ConditionSpec(
            conditionLocalInterface,
            matchType,
            FWP_UINT64,
            pointerValue(valueMemory),
            listOf(valueMemory),
        )
    }

    internal fun loopbackCondition(matchType: Int): ConditionSpec = ConditionSpec(
        conditionFlags,
        matchType,
        FWP_UINT32,
        uint32Value(FWP_CONDITION_FLAG_IS_LOOPBACK),
        emptyList(),
    )

    internal fun remoteAddressCondition(value: String): ConditionSpec {
        return addressCondition(conditionRemoteAddress, value)
    }

    internal fun protocolCondition(protocol: Int, matchType: Int): ConditionSpec =
        ConditionSpec(conditionProtocol, matchType, FWP_UINT8, uint8Value(protocol), emptyList())

    internal fun portCondition(field: Guid, port: Int): ConditionSpec {
        require(port in 1..65_535) { "WFP flow port is invalid" }
        return ConditionSpec(field, FWP_MATCH_EQUAL, FWP_UINT16, uint16Value(port), emptyList())
    }

    internal fun buildUnderlayFlowPermit(
        tunnelInterfaceIndex: Int,
        flow: UnderlayFlow,
        interfaceLuid: Long? = null,
    ): FilterSpec {
        flow.validate(tunnelInterfaceIndex)
        return buildPhysicalFlowPermit(
            DirectFlow(
                flow.interfaceIndex, flow.localAddress, flow.localPort,
                flow.remoteAddress, flow.remotePort, flow.protocol,
            ),
            "permit one scoped TCP underlay flow",
            interfaceLuid,
        )
    }

    internal fun buildDirectFlowPermit(
        tunnelInterfaceIndex: Int,
        flow: DirectFlow,
        interfaceLuid: Long? = null,
    ): FilterSpec {
        flow.validate(tunnelInterfaceIndex)
        return buildPhysicalFlowPermit(flow, "permit one scoped direct flow", interfaceLuid)
    }

    private fun buildPhysicalFlowPermit(flow: DirectFlow, label: String, interfaceLuid: Long?): FilterSpec {
        val family = RouteInputs.ip(flow.remoteAddress).family
        return FilterSpec(
            UUID.randomUUID(),
            if (family == 4) layerTransportOutboundV4 else layerTransportOutboundV6,
            label,
            FWP_ACTION_PERMIT,
            FWP_UINT8,
            WEIGHT_SCOPED_PERMIT,
            FWPM_FILTER_FLAG_CLEAR_ACTION_RIGHT,
            listOf(
                interfaceCondition(interfaceLuid ?: interfaceLuid(flow.interfaceIndex), FWP_MATCH_EQUAL),
                localAddressCondition(flow.localAddress),
                portCondition(conditionLocalPort, flow.localPort),
                remoteAddressCondition(flow.remoteAddress),
                portCondition(conditionRemotePort, flow.remotePort),
                protocolCondition(flow.protocol, FWP_MATCH_EQUAL),
            ),
        )
    }

    internal fun buildWarpTelegramFlowPermit(
        flow: WarpTelegramFlow,
        resolvedInterfaceLuid: Long? = null,
    ): FilterSpec {
        require(flow.localPort in 1..65_535)
        val remote = RouteInputs.ip(flow.remoteAddress)
        require(remote.family == 4 && isScopedWarpTargetAddress(remote.literal, 443))
        require(flow.remotePort == 443 && flow.protocol == IPPROTO_TCP)
        return FilterSpec(
            UUID.randomUUID(),
            layerTransportOutboundV4,
            "permit one scoped WARP TCP flow",
            FWP_ACTION_PERMIT,
            FWP_UINT8,
            WEIGHT_SCOPED_PERMIT,
            FWPM_FILTER_FLAG_CLEAR_ACTION_RIGHT,
            listOf(
                interfaceCondition(resolvedInterfaceLuid ?: interfaceLuid(flow.interfaceIndex), FWP_MATCH_EQUAL),
                localAddressCondition(flow.localAddress),
                portCondition(conditionLocalPort, flow.localPort),
                remoteAddressCondition(remote.literal),
                portCondition(conditionRemotePort, flow.remotePort),
                protocolCondition(flow.protocol, FWP_MATCH_EQUAL),
            ),
        )
    }

    internal fun validateWarpTelegramFlowForTest(
        flow: WarpTelegramFlow,
        plannedInterfaces: Map<String, Int>,
        interfaceName: String,
        localAddresses: Set<String>,
    ) = validateWarpTelegramFlowDetails(flow, plannedInterfaces, interfaceName, localAddresses)

    internal fun buildWarpTelegramFlowPermitForTest(flow: WarpTelegramFlow, interfaceLuid: Long): FilterSpec =
        buildWarpTelegramFlowPermit(flow, interfaceLuid)

    internal fun validateWarpTelegramFlow(flow: WarpTelegramFlow, plannedInterfaces: Map<String, Int>) {
        val networkInterface = java.net.NetworkInterface.getByName(flow.interfaceName)
            ?: throw IllegalArgumentException("WARP scoped interface does not exist")
        require(networkInterface.index == flow.interfaceIndex && networkInterface.isUp) {
            "WARP scoped flow interface identity changed"
        }
        val localAddresses = networkInterface.inetAddresses.asSequence().map {
            it.hostAddress.substringBefore('%')
        }.toSet()
        validateWarpTelegramFlowDetails(flow, plannedInterfaces, networkInterface.name, localAddresses)
    }

    internal fun remoteNetworkCondition(value: String): ConditionSpec {
        val network = RouteInputs.network(value)
        val address = java.net.InetAddress.getByName(network.prefix.substringBeforeLast('/')).address
        val prefix = network.prefix.substringAfterLast('/').toInt()
        return if (address.size == 4) {
            val maskBytes = ByteArray(4) { index ->
                val remaining = prefix - index * 8
                when {
                    remaining >= 8 -> 0xff.toByte()
                    remaining <= 0 -> 0
                    else -> (0xff shl (8 - remaining)).toByte()
                }
            }
            val spec = V4AddressMask()
            spec.address = ipv4HostOrder(address)
            spec.mask = ipv4HostOrder(maskBytes)
            spec.write()
            ConditionSpec(
                conditionRemoteAddress,
                FWP_MATCH_EQUAL,
                FWP_V4_ADDR_MASK,
                pointerValue(spec.pointer),
                listOf(spec),
            )
        } else {
            val spec = V6AddressMask()
            spec.address = address
            spec.prefixLength = prefix.toByte()
            spec.write()
            ConditionSpec(
                conditionRemoteAddress,
                FWP_MATCH_EQUAL,
                FWP_V6_ADDR_MASK,
                pointerValue(spec.pointer),
                listOf(spec),
            )
        }
    }
}

private fun validateWarpTelegramFlowDetails(
    flow: WarpTelegramFlow,
    plannedInterfaces: Map<String, Int>,
    interfaceName: String,
    localAddresses: Set<String>,
) {
    require(flow.interfaceName == interfaceName)
    require(flow.interfaceIndex > 0 && plannedInterfaces[flow.remoteAddress] == flow.interfaceIndex)
    require(flow.remotePort == 443 && flow.protocol == IPPROTO_TCP)
    require(flow.localPort in 1..65_535)
    val local = RouteInputs.ip(flow.localAddress)
    val remote = RouteInputs.ip(flow.remoteAddress)
    require(local.family == 4 && local.literal == flow.localAddress)
    require(remote.family == 4 && remote.literal == flow.remoteAddress)
    require(isScopedWarpTargetAddress(remote.literal, 443))
    require(localAddresses.any { it == local.literal })
}

internal object WindowsWfpAddressConditions {
    fun localAddressCondition(value: String): ConditionSpec = addressCondition(conditionLocalAddress, value)

    fun addressCondition(field: Guid, value: String): ConditionSpec {
        val bytes = RouteInputs.ip(value).let { java.net.InetAddress.getByName(it.literal).address }
        return if (bytes.size == 4) {
            val address = V4AddressMask()
            address.address = ipv4HostOrder(bytes)
            address.mask = -1
            address.write()
            ConditionSpec(field, FWP_MATCH_EQUAL, FWP_V4_ADDR_MASK, pointerValue(address.pointer), listOf(address))
        } else {
            val address = V6AddressMask()
            address.address = bytes
            address.prefixLength = 128.toByte()
            address.write()
            ConditionSpec(field, FWP_MATCH_EQUAL, FWP_V6_ADDR_MASK, pointerValue(address.pointer), listOf(address))
        }
    }
}

internal object WindowsWfpConditionValues {
    // FWP_V4_ADDR_AND_MASK stores numeric IPv4 addresses and masks in host order.
    fun ipv4HostOrder(bytes: ByteArray): Int = ByteBuffer.wrap(bytes).int

    fun pointerValue(pointer: Pointer): ConditionUnion = ConditionUnion().apply {
        setType("pointer")
        this.pointer = pointer
        write()
    }

    fun uint32Value(value: Int): ConditionUnion = ConditionUnion().apply {
        setType("uint32")
        uint32 = value
        write()
    }

    fun uint8Value(value: Int): ConditionUnion {
        require(value in 0..255)
        return ConditionUnion().apply {
            setType("uint8")
            uint8 = value.toByte()
            write()
        }
    }

    fun uint16Value(value: Int): ConditionUnion {
        require(value in 0..65_535)
        return ConditionUnion().apply {
            setType("uint16")
            uint16 = value.toShort()
            write()
        }
    }
}
