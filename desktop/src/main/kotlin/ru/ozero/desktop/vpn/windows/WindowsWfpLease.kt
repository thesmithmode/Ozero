package ru.ozero.desktop.vpn.windows

import ru.ozero.desktop.vpn.routing.WindowsEgressGuardRequest
import ru.ozero.desktop.vpn.routing.WindowsTransferableEgressGuard
import ru.ozero.desktop.vpn.windows.WindowsWfpRuntime.WfpEngine
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard.UnderlayFlow
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard.WarpTelegramFlow
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard.DirectFlow
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard.publicationLock
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard.activeGuardLease
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard.ensureLeaseProviderAndSublayer
import ru.ozero.desktop.vpn.windows.WindowsWfpConditions.buildUnderlayFlowPermit
import ru.ozero.desktop.vpn.windows.WindowsWfpConditions.buildWarpTelegramFlowPermit
import ru.ozero.desktop.vpn.windows.WindowsWfpConditions.buildDirectFlowPermit
import ru.ozero.desktop.vpn.windows.WindowsWfpConditions.validateWarpTelegramFlow
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard.buildTransferFilters
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard.validateLeaseRequest
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard.ipv4UnderlayIndex
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard.buildFilters

internal object WindowsWfpLease {
    internal class GuardLease(
        private val lifecycleLease: WindowsGuardLifecycle.Lease,
        private var tunnelInterfaceIndex: Int,
        var underlayInterfaceIndex: Int,
        private var warpTelegramInterfaces: Map<String, Int>,
    ) : WindowsTransferableEgressGuard {
        private var closed = false
        private var held = false
        private val underlayFlowLeases = WindowsScopedFlowLeaseRegistry<UnderlayFlow, WfpEngine>(
            resourceFactory = { WfpEngine(dynamicSession = true) },
            installResource = { engine, flow ->
                ensureLeaseProviderAndSublayer(engine)
                engine.addFilters(scopedFlowFilters(buildUnderlayFlowPermit(tunnelInterfaceIndex, flow)))
            },
            pendingCleanupFailureMessage =
            "Could not close a failed Windows WFP underlay session; refusing another socket lease",
        )
        private val warpTelegramFlowLeases = WindowsScopedFlowLeaseRegistry<WarpTelegramFlow, WfpEngine>(
            resourceFactory = { WfpEngine(dynamicSession = true) },
            installResource = { engine, flow ->
                engine.addFilters(scopedFlowFilters(buildWarpTelegramFlowPermit(flow)))
            },
            pendingCleanupFailureMessage =
            "Could not close a failed WARP scoped WFP session; refusing another socket lease",
        )
        private val directFlowLeases = WindowsScopedFlowLeaseRegistry<DirectFlow, WfpEngine>(
            resourceFactory = { WfpEngine(dynamicSession = true) },
            installResource = { engine, flow ->
                ensureLeaseProviderAndSublayer(engine)
                engine.addFilters(scopedFlowFilters(buildDirectFlowPermit(tunnelInterfaceIndex, flow)))
            },
            pendingCleanupFailureMessage = "Could not close a failed Windows direct WFP session",
        )

        @Synchronized
        fun permitUnderlayFlow(flow: UnderlayFlow): AutoCloseable {
            checkAvailableForFlow()
            return underlayFlowLeases.acquire(
                flow,
                validate = {
                    it.validate(tunnelInterfaceIndex)
                    it.validatePhysicalInterface()
                },
            )
        }

        @Synchronized
        fun prepareUnderlayFlow(flow: UnderlayFlow): WindowsPreparedScopedPermit {
            checkAvailableForFlow()
            return underlayFlowLeases.prepare(flow) {
                it.validate(tunnelInterfaceIndex)
                it.validatePhysicalInterface()
                require(it.interfaceIndex == underlayInterfaceIndex) {
                    "Windows underlay interface changed"
                }
            }
        }

        @Synchronized
        fun prepareDirectFlow(flow: DirectFlow): WindowsPreparedScopedPermit {
            checkAvailableForFlow()
            return directFlowLeases.prepare(flow) {
                it.validate(tunnelInterfaceIndex)
                it.validatePhysicalInterface()
                require(it.interfaceIndex == underlayInterfaceIndex) { "Windows underlay interface changed" }
            }
        }

        @Synchronized
        fun permitWarpTelegramFlow(flow: WarpTelegramFlow): AutoCloseable {
            checkAvailableForFlow()
            return warpTelegramFlowLeases.acquire(flow) {
                validateWarpTelegramFlow(it, warpTelegramInterfaces)
            }
        }

        private fun checkAvailableForFlow() {
            check(!closed && !lifecycleLease.isFiltersRemoved) { "The Windows egress guard is closing" }
            check(!held) { "The Windows egress guard is unavailable" }
        }

        @Synchronized
        override fun hold() {
            check(!closed && !lifecycleLease.isFiltersRemoved) { "The Windows egress guard is closing" }
            if (held) return
            underlayFlowLeases.requireNoLiveLeases()
            directFlowLeases.requireNoLiveLeases()
            warpTelegramFlowLeases.requireNoLiveLeases()
            underlayFlowLeases.closePendingResources()
            directFlowLeases.closePendingResources()
            warpTelegramFlowLeases.closePendingResources()
            WfpEngine().use { it.replaceGuardFilters(buildTransferFilters(), null) }
            held = true
        }

        @Synchronized
        override fun stage(request: WindowsEgressGuardRequest) = with(request) {
            check(!closed && held && !lifecycleLease.isFiltersRemoved) { "The Windows guard is not held" }
            validateLeaseRequest(
                tunnelInterfaceIndex, bypassEndpoints, ownedRoutes, protectedNetworks, warpTelegramEndpoints,
            )
            require(
                permittedEgressInterfaceIndices.size <= 16 &&
                    permittedEgressInterfaceIndices.distinct().size == permittedEgressInterfaceIndices.size &&
                    permittedEgressInterfaceIndices.all { it > 0 && it != tunnelInterfaceIndex },
            )
            // Persist route ownership while both sides of the transaction still block all non-loopback traffic.
            WfpEngine().use { it.replaceGuardFilters(buildTransferFilters(), ownedRoutes) }
        }

        @Synchronized
        override fun resume(request: WindowsEgressGuardRequest) = with(request) {
            check(!closed && held && !lifecycleLease.isFiltersRemoved) { "The Windows guard is not held" }
            validateLeaseRequest(
                tunnelInterfaceIndex, bypassEndpoints, ownedRoutes, protectedNetworks, warpTelegramEndpoints,
            )
            require(
                permittedEgressInterfaceIndices.size <= 16 &&
                    permittedEgressInterfaceIndices.distinct().size == permittedEgressInterfaceIndices.size &&
                    permittedEgressInterfaceIndices.all { it > 0 && it != tunnelInterfaceIndex },
            )
            val nextUnderlay = ipv4UnderlayIndex(bypassEndpoints)
            val filters = buildFilters(
                tunnelInterfaceIndex, permittedEgressInterfaceIndices, bypassEndpoints,
                protectedNetworks, warpTelegramEndpoints,
            )
            // Treat a failed commit as uncertain; keep the guard unavailable until it can be re-held.
            held = false
            try {
                WfpEngine().use { it.replaceGuardFilters(filters, ownedRoutes) }
                this@GuardLease.tunnelInterfaceIndex = tunnelInterfaceIndex
                this@GuardLease.underlayInterfaceIndex = nextUnderlay
                this@GuardLease.warpTelegramInterfaces = warpTelegramEndpoints.associate {
                    it.address to it.interfaceIndex
                }
            } catch (failure: Throwable) {
                try {
                    hold()
                } catch (cleanupFailure: Throwable) {
                    failure.addSuppressed(cleanupFailure)
                }
                throw failure
            }
        }

        @Synchronized
        override fun close() {
            if (closed) return
            underlayFlowLeases.requireNoLiveLeases()
            directFlowLeases.requireNoLiveLeases()
            warpTelegramFlowLeases.requireNoLiveLeases()
            try {
                underlayFlowLeases.closePendingResources()
                directFlowLeases.closePendingResources()
                warpTelegramFlowLeases.closePendingResources()
                lifecycleLease.close()
                closed = true
            } catch (failure: WindowsEgressGuardException) {
                throw failure
            } catch (failure: Throwable) {
                throw WindowsEgressGuardException("Could not remove the Windows WFP egress guard", failure)
            } finally {
                if (lifecycleLease.isFiltersRemoved) {
                    synchronized(publicationLock) {
                        if (activeGuardLease === this) activeGuardLease = null
                    }
                }
            }
        }
    }
}
