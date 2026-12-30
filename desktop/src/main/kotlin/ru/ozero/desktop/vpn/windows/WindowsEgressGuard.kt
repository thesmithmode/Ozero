package ru.ozero.desktop.vpn.windows

import ru.ozero.desktop.vpn.routing.RouteInputs
import ru.ozero.desktop.vpn.routing.WindowsEgressGuardRequest
import java.lang.ref.Reference
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import ru.ozero.desktop.vpn.windows.WindowsWfpRuntime.WfpEngine
import ru.ozero.desktop.vpn.windows.WindowsWfpNativeMemory.wideString
import ru.ozero.desktop.vpn.windows.WindowsWfpNativeMemory.displayData
import ru.ozero.desktop.vpn.windows.WindowsWfpConditions.interfaceLuid
import ru.ozero.desktop.vpn.windows.WindowsWfpLease.GuardLease
import ru.ozero.desktop.vpn.windows.WindowsWfpNative.Guid
import ru.ozero.desktop.vpn.windows.WindowsWfpNative.ByteBlob
import ru.ozero.desktop.vpn.windows.WindowsWfpNative.ConditionUnion
import ru.ozero.desktop.vpn.windows.WindowsWfpNative.WfpFilter
import ru.ozero.desktop.vpn.windows.WindowsWfpNative.WfpProvider
import ru.ozero.desktop.vpn.windows.WindowsWfpNative.WfpSublayer

/** Persistent Windows Filtering Platform lease protecting full-tunnel or explicitly routed address ranges. */
internal object WindowsEgressGuard {
    internal const val RPC_C_AUTHN_WINNT = 10
    internal const val FWP_E_FILTER_NOT_FOUND = 0x80320003L
    internal const val FWP_E_PROVIDER_NOT_FOUND = 0x80320005L
    internal const val FWP_E_SUBLAYER_NOT_FOUND = 0x80320007L
    internal const val FWP_UINT8 = 1
    internal const val FWP_UINT32 = 3
    internal const val FWP_UINT64 = 4
    internal const val FWP_UINT16 = 2

    // FWP_UINT8 filter weights select one of sixteen ordered BFE ranges.
    internal const val WEIGHT_GENERAL_PERMIT = 2
    internal const val WEIGHT_TELEGRAM_BLOCK = 3
    internal const val WEIGHT_SCOPED_PERMIT = 15
    internal const val FWP_V4_ADDR_MASK = 0x100
    internal const val FWP_V6_ADDR_MASK = 0x101

    internal const val FWP_MATCH_EQUAL = 0
    internal const val FWP_MATCH_FLAGS_ALL_SET = 6
    internal const val FWP_MATCH_FLAGS_NONE_SET = 8
    internal const val FWP_MATCH_NOT_EQUAL = 10

    internal const val FWP_ACTION_BLOCK = 0x1001
    internal const val FWP_ACTION_PERMIT = 0x1002
    internal const val FWP_CONDITION_FLAG_IS_LOOPBACK = 1

    internal const val FWPM_PROVIDER_FLAG_PERSISTENT = 1
    internal const val FWPM_SUBLAYER_FLAG_PERSISTENT = 1
    internal const val FWPM_FILTER_FLAG_PERSISTENT = 1
    internal const val FWPM_FILTER_FLAG_CLEAR_ACTION_RIGHT = 8
    internal const val FWPM_SESSION_FLAG_DYNAMIC = 1

    private const val PROCESS_GUARD_MUTEX_NAME = "Global\\Ozero.FullTunnel.WfpGuard.v1"
    internal const val RECOVERY_PREFIX = "OZERO-WFP-GUARD-V1:"

    private val activeInProcess = AtomicBoolean(false)
    private val lifecycle = WindowsGuardLifecycle(activeInProcess, ::acquireGlobalSemaphore)

    internal val providerKey = Guid.from("57a74d0b-7835-4d4e-8d45-747a7dbb6d91")
    internal val subLayerKey = Guid.from("78f469e2-e566-42ee-9f1a-6bc72d5d09bb")
    internal val testUniversalSubLayerKey = Guid.from("eebecc03-ced4-4380-819a-2734397b2b74")
    internal val markerFilterId: UUID = UUID.fromString("c5099349-905b-49ce-a765-58b77f2b48a1")
    internal val MARKER_FILTER_KEY: String = markerFilterId.toString()
    internal val markerFilterKey = Guid.from(markerFilterId)
    internal val layerOutboundV4 = Guid.from("1e5c9fae-8a84-4135-a331-950b54229ecd")
    internal val layerOutboundV6 = Guid.from("a3b3ab6b-3564-488c-9117-f34e82142763")
    internal val layerTransportOutboundV4 = Guid.from("09e61aea-d214-46e2-9b21-b26b0b2f28c8")
    internal val layerTransportOutboundV6 = Guid.from("e1735bde-013f-4655-b351-a49e15762df0")
    internal val conditionLocalInterface = Guid.from("4cd62a49-59c3-4969-b7f3-bda5d32890a4")
    internal val conditionLocalAddress = Guid.from("d9ee00de-c1ef-4617-bfe3-ffd8f5a08957")
    internal val conditionRemoteAddress = Guid.from("b235ae9a-1d64-49b8-a44c-5ff3d9095045")
    internal val conditionProtocol = Guid.from("3971ef2b-623e-4f9a-8cb1-6e79b806b9a7")
    internal val conditionLocalPort = Guid.from("0c1ba1af-5765-453f-af22-a8f791ac775b")
    internal val conditionRemotePort = Guid.from("c35a604d-d22b-4e1a-91b4-68f674ee674b")
    internal val conditionFlags = Guid.from("632ce23b-5167-435c-86d7-e903684aa80c")

    internal val publicationLock = Any()

    @Volatile
    internal var activeGuardLease: GuardLease? = null

    internal data class UnderlayFlow(
        val interfaceIndex: Int,
        val localAddress: String,
        val localPort: Int,
        val remoteAddress: String,
        val remotePort: Int,
        val protocol: Int = IPPROTO_TCP,
    ) {
        fun validate(tunnelInterfaceIndex: Int) = validateUnderlayFlow(this, tunnelInterfaceIndex)

        fun validatePhysicalInterface() {
            val localInet = java.net.InetAddress.getByName(RouteInputs.ip(localAddress).literal)
            val networkInterface = java.net.NetworkInterface.getByIndex(interfaceIndex)
                ?: throw IllegalArgumentException("Underlay flow interface does not exist")
            requirePhysicalAdapter(
                localInet,
                networkInterface.isUp,
                networkInterface::isLoopback,
                networkInterface::isVirtual,
                networkInterface::getHardwareAddress,
                { networkInterface.inetAddresses.asSequence() },
            )
        }

        internal fun requirePhysicalAdapter(
            local: java.net.InetAddress,
            up: Boolean,
            loopback: () -> Boolean,
            virtual: () -> Boolean,
            hardwareAddress: () -> ByteArray?,
            addresses: () -> Sequence<java.net.InetAddress>,
        ) {
            require(
                up &&
                    !loopback() &&
                    !virtual() &&
                    hardwareAddress() != null &&
                    addresses().any { it == local }
            ) { "Underlay flow interface is not a verified physical interface for the local address" }
        }
    }

    internal data class WarpTelegramFlow(
        val interfaceName: String,
        val interfaceIndex: Int,
        val localAddress: String,
        val localPort: Int,
        val remoteAddress: String,
        val remotePort: Int = 443,
        val protocol: Int = IPPROTO_TCP,
    )

    /** A single service-owned socket, never a destination-wide or process-wide exemption. */
    internal data class DirectFlow(
        val interfaceIndex: Int,
        val localAddress: String,
        val localPort: Int,
        val remoteAddress: String,
        val remotePort: Int,
        val protocol: Int,
    ) {
        fun validate(tunnelInterfaceIndex: Int) = validateDirectFlow(this, tunnelInterfaceIndex)

        fun validatePhysicalInterface() {
            UnderlayFlow(interfaceIndex, localAddress, localPort, remoteAddress, 443).validatePhysicalInterface()
        }
    }

    internal const val IPPROTO_TCP = 6
    internal const val IPPROTO_UDP = 17

    data class BypassEndpoint(
        val address: String,
        val interfaceIndex: Int,
        val hardwareInterface: Boolean,
    )

    data class WarpTelegramEndpoint(
        val address: String,
        val interfaceIndex: Int,
    )

    data class OwnedRoute(
        val destinationPrefix: String,
        val interfaceIndex: Int,
        val nextHop: String,
        val routeMetric: Int,
    )

    /**
     * Installs WFP filters before the caller changes the route table. [recoverRoute] is called
     * only for exact route tuples recorded by a previous, crashed Ozero guard lease.
     */
    fun acquire(
        tunnelInterfaceIndex: Int,
        bypassEndpoints: List<BypassEndpoint>,
        ownedRoutes: List<OwnedRoute>,
        protectedNetworks: List<String> = emptyList(),
        permittedEgressInterfaceIndices: List<Int> = emptyList(),
        warpTelegramEndpoints: List<WarpTelegramEndpoint> = emptyList(),
        recoverRoute: (OwnedRoute) -> Unit,
    ): AutoCloseable {
        require(System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) {
            "Windows egress guard can only run on Windows"
        }
        val request = WindowsEgressGuardRequest(
            tunnelInterfaceIndex,
            bypassEndpoints,
            ownedRoutes,
            protectedNetworks,
            permittedEgressInterfaceIndices,
            warpTelegramEndpoints,
            recoverRoute,
        )
        val lease = installPersistentGuard(request, lifecycle, { WfpEngine() }, ::interfaceLuid)
        val ipv4Underlay = ipv4UnderlayIndex(bypassEndpoints)
        return GuardLease(
            lease,
            tunnelInterfaceIndex,
            ipv4Underlay,
            warpTelegramEndpoints.associate { it.address to it.interfaceIndex },
        ).also { guard -> synchronized(publicationLock) { activeGuardLease = guard } }
    }

    internal fun installPersistentGuard(
        request: WindowsEgressGuardRequest,
        lifecycle: WindowsGuardLifecycle,
        openEngine: () -> WfpEngine,
        luidFor: (Int) -> Long,
    ): WindowsGuardLifecycle.Lease = with(request) {
        validateRequest(tunnelInterfaceIndex, bypassEndpoints, ownedRoutes, protectedNetworks, warpTelegramEndpoints)
        require(
            permittedEgressInterfaceIndices.size <= 16 &&
                permittedEgressInterfaceIndices.distinct().size == permittedEgressInterfaceIndices.size &&
                permittedEgressInterfaceIndices.all { it > 0 && it != tunnelInterfaceIndex }
        ) { "Windows bridge egress interface list is invalid" }
        try {
            lifecycle.acquire {
                openEngine().use { engine ->
                    recoverPreviousLease(engine, recoverRoute)
                    ensureProviderAndSublayer(engine)
                    val owner = UUID.randomUUID()
                    val filters = buildFilters(
                        tunnelInterfaceIndex,
                        permittedEgressInterfaceIndices,
                        bypassEndpoints,
                        protectedNetworks,
                        warpTelegramEndpoints,
                        luidFor,
                    )
                    require(filters.isNotEmpty()) { "Windows WFP guard has no filters" }
                    require(filters.size <= WindowsEgressGuardLimits.MAX_FILTERS) {
                        "Windows WFP guard has too many filters"
                    }
                    val allKeys = filters.dropLast(1).map { it.key.toString() } + markerFilterKey.toString()
                    val recovery = RecoveryRecord(owner, allKeys, ownedRoutes).encode()
                    engine.addFilters(attachRecoveryMarker(filters, recovery))
                }
                val removeFilters = {
                    openEngine().use { engine ->
                        val record = engine.readMarker()
                            ?: throw WindowsEgressGuardException(
                                "Windows WFP recovery marker disappeared before guard cleanup",
                            )
                        engine.deleteFilters(record.filterKeys.map { Guid.from(it) })
                    }
                }
                removeFilters
            }
        } catch (failure: Throwable) {
            if (failure is WindowsEgressGuardException || failure is IllegalArgumentException) throw failure
            throw WindowsEgressGuardException("Could not install the persistent Windows WFP egress guard", failure)
        }
    }

    /** Recover an orphaned persistent lease only while no live app instance owns it. */
    fun recoverOrphanedLease(recoverRoute: (OwnedRoute) -> Unit) {
        require(System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) {
            "Windows egress guard can only recover on Windows"
        }
        lifecycle.recover {
            WfpEngine().use { engine -> recoverPreviousLease(engine, recoverRoute) }
        }
    }

    internal fun ipv4UnderlayIndex(endpoints: Collection<BypassEndpoint>): Int =
        endpoints.firstOrNull { RouteInputs.ip(it.address).family == 4 }?.interfaceIndex ?: 0

    /** Adds one socket-scoped underlay permit while the full-tunnel guard remains active. */
    fun permitUnderlayFlow(flow: UnderlayFlow): AutoCloseable {
        val lease = activeGuardLease
            ?: throw WindowsEgressGuardException("A Windows underlay flow requires an active egress guard")
        return lease.permitUnderlayFlow(flow)
    }

    internal fun prepareUnderlayFlow(flow: UnderlayFlow): WindowsPreparedScopedPermit {
        val lease = activeGuardLease
            ?: throw WindowsEgressGuardException("A Windows underlay flow requires an active egress guard")
        return lease.prepareUnderlayFlow(flow)
    }

    internal fun prepareDirectFlow(flow: DirectFlow): WindowsPreparedScopedPermit {
        val lease = activeGuardLease
            ?: throw WindowsEgressGuardException("A Windows direct flow requires an active egress guard")
        return lease.prepareDirectFlow(flow)
    }

    fun permitWarpTelegramFlow(flow: WarpTelegramFlow): AutoCloseable {
        val lease = activeGuardLease
            ?: throw WindowsEgressGuardException("A WARP scoped flow requires an active egress guard")
        return lease.permitWarpTelegramFlow(flow)
    }

    fun underlayInterfaceIndex(): Int {
        val interfaceIndex = activeGuardLease?.underlayInterfaceIndex
            ?: throw WindowsEgressGuardException("A Windows underlay flow requires an active egress guard")
        if (interfaceIndex <= 0) {
            throw WindowsEgressGuardException("Windows underlay requires a verified IPv4 upstream interface")
        }
        return interfaceIndex
    }

    private fun validateRequest(
        tunnelInterfaceIndex: Int,
        bypassEndpoints: List<BypassEndpoint>,
        ownedRoutes: List<OwnedRoute>,
        protectedNetworks: List<String>,
        warpTelegramEndpoints: List<WarpTelegramEndpoint>,
    ) = WindowsEgressGuardValidation.validateRequest(
        tunnelInterfaceIndex, bypassEndpoints, ownedRoutes, protectedNetworks, warpTelegramEndpoints,
    )

    internal fun validateLeaseRequest(
        tunnelInterfaceIndex: Int,
        bypassEndpoints: List<BypassEndpoint>,
        ownedRoutes: List<OwnedRoute>,
        protectedNetworks: List<String>,
        warpTelegramEndpoints: List<WarpTelegramEndpoint>,
    ) = validateRequest(tunnelInterfaceIndex, bypassEndpoints, ownedRoutes, protectedNetworks, warpTelegramEndpoints)

    private fun validateWarpTelegramEndpoints(
        tunnelInterfaceIndex: Int,
        warpTelegramEndpoints: List<WarpTelegramEndpoint>,
    ) = WindowsEgressGuardValidation.validateWarpTelegramEndpoints(tunnelInterfaceIndex, warpTelegramEndpoints)

    internal fun validateWarpTelegramEndpointsForTest(
        tunnelInterfaceIndex: Int,
        endpoints: List<WarpTelegramEndpoint>,
    ) = validateWarpTelegramEndpoints(tunnelInterfaceIndex, endpoints)

    private fun recoverPreviousLease(engine: WfpEngine, recoverRoute: (OwnedRoute) -> Unit) {
        val previous = engine.readMarker()
        if (previous == null) {
            if (engine.providerExists() && engine.hasProviderFilters()) {
                throw WindowsEgressGuardException(
                    "Ozero WFP filters exist without a recovery marker; " +
                        "keeping them installed for fail-closed recovery",
                )
            }
            return
        }

        previous.routes.asReversed().forEach(recoverRoute)
        engine.deleteFilters(previous.filterKeys.map { Guid.from(it) })
    }

    internal fun ensureLeaseProviderAndSublayer(engine: WfpEngine) = ensureProviderAndSublayer(engine)

    private fun ensureProviderAndSublayer(engine: WfpEngine) {
        engine.transaction {
            if (!engine.providerExists()) {
                val provider = WfpProvider()
                provider.providerKey = providerKey
                val display = displayData("Ozero full-tunnel egress guard", "Persistent owner-specific WFP provider")
                provider.displayData = display.value
                provider.flags = FWPM_PROVIDER_FLAG_PERSISTENT
                provider.providerData = ByteBlob()
                provider.serviceName = null
                provider.write()
                engine.check(
                    "FwpmProviderAdd0",
                    engine.api.fwpm("FwpmProviderAdd0", engine.handle, provider.pointer, null),
                )
                Reference.reachabilityFence(display.memory)
                Reference.reachabilityFence(provider)
            }
            if (!engine.sublayerExists()) {
                val sublayer = WfpSublayer()
                sublayer.subLayerKey = subLayerKey
                val display = displayData("Ozero full-tunnel egress guard", "Persistent egress guard filter sublayer")
                sublayer.displayData = display.value
                sublayer.flags = FWPM_SUBLAYER_FLAG_PERSISTENT
                sublayer.providerKey = providerKey.pointer
                sublayer.providerData = ByteBlob()
                sublayer.weight = 0xFFFF.toShort()
                sublayer.write()
                engine.check(
                    "FwpmSubLayerAdd0",
                    engine.api.fwpm("FwpmSubLayerAdd0", engine.handle, sublayer.pointer, null),
                )
                Reference.reachabilityFence(display.memory)
                Reference.reachabilityFence(sublayer)
            }
        }
    }

    /** A transfer has no trusted tunnel or endpoint; only loopback remains usable. */
    internal fun buildTransferFiltersForTest(): List<FilterSpec> = buildTransferFilters()

    internal fun buildTransferFilters(): List<FilterSpec> = buildTransferPolicyFilters()

    internal fun buildFilters(
        tunnelInterfaceIndex: Int,
        permittedEgressInterfaceIndices: List<Int>,
        bypassEndpoints: List<BypassEndpoint>,
        protectedNetworks: List<String>,
        warpTelegramEndpoints: List<WarpTelegramEndpoint>,
        luidFor: (Int) -> Long = ::interfaceLuid,
    ): List<FilterSpec> = buildPolicyFilters(
        tunnelInterfaceIndex, permittedEgressInterfaceIndices, bypassEndpoints,
        protectedNetworks, warpTelegramEndpoints, luidFor,
    )

    internal fun buildFiltersForTest(
        tunnelInterfaceIndex: Int,
        permittedEgressInterfaceIndices: List<Int>,
        bypassEndpoints: List<BypassEndpoint>,
        protectedNetworks: List<String>,
        interfaceLuidResolver: (Int) -> Long,
        warpTelegramEndpoints: List<WarpTelegramEndpoint> = emptyList(),
    ): List<FilterSpec> = buildFilters(
        tunnelInterfaceIndex,
        permittedEgressInterfaceIndices,
        bypassEndpoints,
        protectedNetworks,
        warpTelegramEndpoints,
        interfaceLuidResolver,
    )

    internal fun attachRecoveryMarker(filters: List<FilterSpec>, recovery: String): List<FilterSpec> {
        require(filters.isNotEmpty()) { "Windows WFP guard needs a filter for recovery metadata" }
        val marker = filters.last().copy(
            key = markerFilterKey.asUuid(),
            descriptionOverride = RECOVERY_PREFIX + recovery,
        )
        return filters.dropLast(1) + marker
    }

    internal fun filterStructureForTest(
        spec: FilterSpec,
        filterProvider: Guid? = providerKey,
        filterSubLayer: Guid = subLayerKey,
    ): Pair<WfpFilter, List<Any>> = filterStructure(spec, filterProvider, filterSubLayer)

    private fun isGlobalUnicast(value: String): Boolean =
        WindowsEgressGuardValidation.isGlobalUnicast(value, ::matchesPrefix)

    private fun matchesPrefix(addressBytes: ByteArray, prefix: String): Boolean =
        windowsAddressMatchesPrefix(addressBytes, prefix)

    private fun portCondition(field: Guid, port: Int): ConditionSpec = WindowsWfpConditions.portCondition(field, port)

    private fun uint8Value(value: Int): ConditionUnion = WindowsWfpConditionValues.uint8Value(value)

    private fun uint16Value(value: Int): ConditionUnion = WindowsWfpConditionValues.uint16Value(value)

    private fun acquireGlobalSemaphore(): SemaphoreLease =
        acquireGuardSemaphore { JnaWindowsLibrary(WindowsSystemLibraries.kernel32) }

    internal fun acquireGuardSemaphore(load: () -> WindowsLibraryCalls): SemaphoreLease {
        val kernel32 = try {
            load()
        } catch (failure: Throwable) {
            throw WindowsEgressGuardException("Could not load kernel32.dll for WFP lease coordination", failure)
        }
        val name = wideString(PROCESS_GUARD_MUTEX_NAME)
        val handle = kernel32.pointer("CreateSemaphoreW", null, 1, 1, name)
            ?: throw WindowsEgressGuardException("CreateSemaphoreW could not create the WFP guard lease semaphore")
        val wait = kernel32.int("WaitForSingleObject", handle, 0)
        if (wait != WAIT_OBJECT_0) {
            kernel32.int("CloseHandle", handle)
            val reason = if (wait == WAIT_TIMEOUT) {
                "Another process already owns the Windows full-tunnel guard"
            } else {
                "WaitForSingleObject failed for the Windows guard semaphore: $wait"
            }
            throw WindowsEgressGuardException(reason)
        }
        return SemaphoreLease(
            releaseSemaphore = { kernel32.int("ReleaseSemaphore", handle, 1, null) },
            closeHandle = { kernel32.int("CloseHandle", handle) },
        )
    }

    internal fun filterStructure(
        spec: FilterSpec,
        filterProvider: Guid? = providerKey,
        filterSubLayer: Guid = subLayerKey,
    ): Pair<WfpFilter, List<Any>> = marshalFilterStructure(spec, filterProvider, filterSubLayer)

    internal class SemaphoreLease(
        releaseSemaphore: () -> Int,
        closeHandle: () -> Int,
    ) : WindowsEgressSemaphoreLease(releaseSemaphore, closeHandle)

    internal class TestFlowFilterLease(
        private val session: AutoCloseable,
        val filterKey: String,
    ) : AutoCloseable {
        override fun close() = session.close()
    }

    internal data class FilterSpec(
        val key: UUID,
        val layer: Guid,
        val label: String,
        val action: Int,
        val weightType: Int,
        val weight: Int,
        val flags: Int,
        val conditions: List<ConditionSpec>,
        val descriptionOverride: String? = null,
    )

    internal data class ConditionSpec(
        val fieldKey: Guid,
        val matchType: Int,
        val type: Int,
        val value: ConditionUnion,
        val retained: List<Any>,
    )

    internal data class RecoveryRecord(
        val owner: UUID,
        val filterKeys: List<String>,
        val routes: List<OwnedRoute>,
    ) {
        fun encode(): String = WindowsEgressRecoveryRecordCodec.encode(this)

        companion object {
            fun decode(description: String): RecoveryRecord = WindowsEgressRecoveryRecordCodec.decode(description)
        }
    }

    private const val WAIT_OBJECT_0 = 0
    private const val WAIT_TIMEOUT = 0x102
}

internal class WindowsEgressGuardException(
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)
