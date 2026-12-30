package ru.ozero.desktop.vpn.windows

import java.util.UUID
import ru.ozero.desktop.vpn.routing.RouteInputs
import ru.ozero.desktop.vpn.windows.WindowsWfpRuntime.WfpEngine
import ru.ozero.desktop.vpn.windows.WindowsWfpNative.Guid
import ru.ozero.desktop.vpn.windows.WindowsWfpConditions.portCondition
import ru.ozero.desktop.vpn.windows.WindowsWfpConditions.remoteAddressCondition
import ru.ozero.desktop.vpn.windows.WindowsWfpConditions.protocolCondition
import ru.ozero.desktop.vpn.windows.WindowsWfpConditions.buildUnderlayFlowPermit
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard.TestFlowFilterLease
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard.FilterSpec
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard.UnderlayFlow
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard.testUniversalSubLayerKey
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard.layerTransportOutboundV4
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard.FWP_ACTION_BLOCK
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard.FWP_UINT8
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard.FWPM_FILTER_FLAG_CLEAR_ACTION_RIGHT
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard.conditionRemotePort
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard.IPPROTO_TCP
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard.FWP_MATCH_EQUAL

internal object WindowsWfpTestSupport {
    internal fun installDifferentialBlockForTest(remoteAddress: String): TestFlowFilterLease {
        require(System.getProperty("os.name").startsWith("Windows", ignoreCase = true))
        return installTemporaryFilter(differentialBlockSpec(remoteAddress), WfpEngine(dynamicSession = true))
    }

    internal fun differentialBlockSpec(remoteAddress: String): FilterSpec {
        val address = RouteInputs.ip(remoteAddress)
        require(
            address.family == 4 &&
                WindowsEgressGuardValidation.isGlobalUnicast(address.literal, ::windowsAddressMatchesPrefix),
        )
        return FilterSpec(
            UUID.randomUUID(),
            layerTransportOutboundV4,
            "temporary exact scoped test block",
            FWP_ACTION_BLOCK,
            FWP_UINT8,
            1,
            FWPM_FILTER_FLAG_CLEAR_ACTION_RIGHT,
            listOf(
                remoteAddressCondition(address.literal),
                portCondition(conditionRemotePort, 443),
                protocolCondition(IPPROTO_TCP, FWP_MATCH_EQUAL),
            ),
        )
    }

    internal fun permitUnderlayFlowForTest(flow: UnderlayFlow): TestFlowFilterLease {
        require(System.getProperty("os.name").startsWith("Windows", ignoreCase = true))
        flow.validate(tunnelInterfaceIndex = 0)
        flow.validatePhysicalInterface()
        val spec = buildUnderlayFlowPermit(tunnelInterfaceIndex = 0, flow = flow)
        return installTemporaryFilter(spec, WfpEngine(dynamicSession = true))
    }

    internal fun installTemporaryFilter(spec: FilterSpec, engine: WfpEngine): TestFlowFilterLease {
        try {
            engine.addFilters(listOf(spec), provider = null, subLayer = testUniversalSubLayerKey)
            return TestFlowFilterLease(engine, spec.key.toString())
        } catch (failure: Throwable) {
            runCatching { engine.close() }.onFailure(failure::addSuppressed)
            throw failure
        }
    }

    internal fun testFilterExists(filterKey: String): Boolean = WfpEngine().use { engine ->
        engine.filterExists(Guid.from(filterKey))
    }
}
