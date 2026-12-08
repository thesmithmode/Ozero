package ru.ozero.desktop.vpn.windows

import com.sun.jna.Function
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.NativeLibrary
import com.sun.jna.Pointer
import com.sun.jna.Structure
import com.sun.jna.Union
import org.json.JSONArray
import org.json.JSONObject
import ru.ozero.desktop.engines.tgwss.TelegramDestination
import ru.ozero.desktop.vpn.routing.RouteInputs
import java.lang.ref.Reference
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/** Persistent Windows Filtering Platform lease protecting full-tunnel or explicitly routed address ranges. */
internal object WindowsEgressGuard {
    private const val RPC_C_AUTHN_WINNT = 10
    private const val FWP_E_FILTER_NOT_FOUND = 0x80320003L
    private const val FWP_E_PROVIDER_NOT_FOUND = 0x80320005L
    private const val FWP_E_SUBLAYER_NOT_FOUND = 0x80320007L
    private const val FWP_EMPTY = 0
    private const val FWP_UINT8 = 1
    private const val FWP_UINT16 = 2
    private const val FWP_UINT32 = 3
    private const val FWP_UINT64 = 4
    private const val FWP_UINT16 = 2
    private const val FWP_V4_ADDR_MASK = 0x100
    private const val FWP_V6_ADDR_MASK = 0x101

    private const val FWP_MATCH_EQUAL = 0
    private const val FWP_MATCH_FLAGS_ALL_SET = 6
    private const val FWP_MATCH_FLAGS_NONE_SET = 8
    private const val FWP_MATCH_NOT_EQUAL = 10

    internal const val FWP_ACTION_BLOCK = 0x1001
    internal const val FWP_ACTION_PERMIT = 0x1002
    private const val FWP_CONDITION_FLAG_IS_LOOPBACK = 1

    private const val FWPM_PROVIDER_FLAG_PERSISTENT = 1
    private const val FWPM_SUBLAYER_FLAG_PERSISTENT = 1
    private const val FWPM_FILTER_FLAG_PERSISTENT = 1
    internal const val FWPM_FILTER_FLAG_CLEAR_ACTION_RIGHT = 8
    private const val FWPM_FILTER_FLAG_DISABLED = 0x20
    private const val FWPM_SESSION_FLAG_DYNAMIC = 1

    private const val PROCESS_GUARD_MUTEX_NAME = "Global\\Ozero.FullTunnel.WfpGuard.v1"
    internal const val RECOVERY_PREFIX = "OZERO-WFP-GUARD-V1:"
    internal const val SUBLAYER_KEY = "78f469e2-e566-42ee-9f1a-6bc72d5d09bb"
    internal const val SUBLAYER_WEIGHT = 0xFFFF
    private const val MAX_RECOVERY_BYTES = 1_000_000
    private const val MAX_FILTERS = 1024
    private const val MAX_ROUTES = 1024

    private val activeInProcess = AtomicBoolean(false)
    private val lifecycle = WindowsGuardLifecycle(activeInProcess, ::acquireGlobalSemaphore)

    private val providerKey = Guid.from("57a74d0b-7835-4d4e-8d45-747a7dbb6d91")
    private val subLayerKey = Guid.from("78f469e2-e566-42ee-9f1a-6bc72d5d09bb")
    private val testUniversalSubLayerKey = Guid.from("eebecc03-ced4-4380-819a-2734397b2b74")
    internal const val MARKER_FILTER_KEY = "c5099349-905b-49ce-a765-58b77f2b48a1"
    private val markerFilterKey = Guid.from(MARKER_FILTER_KEY)

    private val layerOutboundV4 = Guid.from("1e5c9fae-8a84-4135-a331-950b54229ecd")
    private val layerOutboundV6 = Guid.from("a3b3ab6b-3564-488c-9117-f34e82142763")
    private val layerTransportOutboundV4 = Guid.from("09e61aea-d214-46e2-9b21-b26b0b2f28c8")
    private val layerTransportOutboundV6 = Guid.from("e1735bde-013f-4655-b351-a49e15762df0")
    private val conditionLocalInterface = Guid.from("4cd62a49-59c3-4969-b7f3-bda5d32890a4")
    private val conditionLocalAddress = Guid.from("d9ee00de-c1ef-4617-bfe3-ffd8f5a08957")
    private val conditionRemoteAddress = Guid.from("b235ae9a-1d64-49b8-a44c-5ff3d9095045")
    private val conditionProtocol = Guid.from("3971ef2b-623e-4f9a-8cb1-6e79b806b9a7")
    private val conditionLocalPort = Guid.from("0c1ba1af-5765-453f-af22-a8f791ac775b")
    private val conditionRemotePort = Guid.from("c35a604d-d22b-4e1a-91b4-68f674ee674b")
    private val conditionFlags = Guid.from("632ce23b-5167-435c-86d7-e903684aa80c")

    @Volatile
    private var activeGuardLease: GuardLease? = null

    internal data class UnderlayFlow(
        val interfaceIndex: Int,
        val localAddress: String,
        val localPort: Int,
        val remoteAddress: String,
        val remotePort: Int,
        val protocol: Int = IPPROTO_TCP,
    ) {
        fun validate(tunnelInterfaceIndex: Int) {
            require(interfaceIndex > 0 && interfaceIndex != tunnelInterfaceIndex) {
                "Underlay flow must use a physical interface outside the tunnel"
            }
            require(protocol == IPPROTO_TCP && remotePort == 443) {
                "Underlay flow must use TCP port 443"
            }
            require(localPort in 1..65_535) { "Underlay flow local port is invalid" }
            require(remotePort in 1..65_535) { "Underlay flow remote port is invalid" }
            val local = RouteInputs.ip(localAddress)
            val remote = RouteInputs.ip(remoteAddress)
            require(local.literal == localAddress && remote.literal == remoteAddress) {
                "Underlay flow addresses must be canonical numeric literals"
            }
            require(local.family == 4 && remote.family == 4) {
                "Windows Telegram underlay currently accepts only verified IPv4 endpoints"
            }
            val localInet = java.net.InetAddress.getByName(local.literal)
            require(
                !localInet.isAnyLocalAddress &&
                    !localInet.isLoopbackAddress &&
                    !localInet.isLinkLocalAddress &&
                    !localInet.isMulticastAddress
            ) { "Underlay flow local address is not a physical unicast address" }
            require(isGlobalUnicast(remote.literal)) {
                "Underlay flow remote address must be globally routable"
            }
        }

        fun validatePhysicalInterface() {
            val localInet = java.net.InetAddress.getByName(RouteInputs.ip(localAddress).literal)
            val networkInterface = java.net.NetworkInterface.getByIndex(interfaceIndex)
                ?: throw IllegalArgumentException("Underlay flow interface does not exist")
            require(
                networkInterface.isUp &&
                    !networkInterface.isLoopback &&
                    !networkInterface.isVirtual &&
                    networkInterface.hardwareAddress != null &&
                    networkInterface.inetAddresses.asSequence().any { it == localInet }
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

    private const val IPPROTO_TCP = 6
    private const val IPPROTO_UDP = 17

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

    data class WarpTelegramEndpoint(val address: String, val interfaceIndex: Int)

    data class WarpTelegramFlow(
        val interfaceIndex: Int,
        val localAddress: String,
        val localPort: Int,
        val remoteAddress: String,
        val remotePort: Int = 443,
        val protocol: Int = IPPROTO_TCP,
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
        validateRequest(tunnelInterfaceIndex, bypassEndpoints, ownedRoutes, protectedNetworks, warpTelegramEndpoints)
        require(
            permittedEgressInterfaceIndices.size <= 16 &&
                permittedEgressInterfaceIndices.distinct().size == permittedEgressInterfaceIndices.size &&
                permittedEgressInterfaceIndices.all { it > 0 && it != tunnelInterfaceIndex }
        ) { "Windows bridge egress interface list is invalid" }
        val lease = try {
            lifecycle.acquire {
                WfpEngine().use { engine ->
                    recoverPreviousLease(engine, recoverRoute)
                    ensureProviderAndSublayer(engine)
                    val owner = UUID.randomUUID()
                    val filters = buildFilters(
                        tunnelInterfaceIndex,
                        permittedEgressInterfaceIndices,
                        bypassEndpoints,
                        protectedNetworks,
                        warpTelegramEndpoints,
                    )
                    require(filters.size + 1 <= MAX_FILTERS) { "Windows WFP guard has too many filters" }
                    val allKeys = filters.map { it.key.toString() } + markerFilterKey.toString()
                    val recovery = RecoveryRecord(owner, allKeys, ownedRoutes).encode()
                    val marker = markerFilter(recovery)
                    engine.addFilters(filters + marker)
                }
                val removeFilters = {
                    WfpEngine().use { engine ->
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
        val ipv4Underlay = bypassEndpoints.firstOrNull { RouteInputs.ip(it.address).family == 4 }?.interfaceIndex ?: 0
        return GuardLease(
            lease,
            tunnelInterfaceIndex,
            ipv4Underlay,
            warpTelegramEndpoints.associate { it.address to it.interfaceIndex },
        ).also { activeGuardLease = it }
    }

    fun permitWarpTelegramFlow(flow: WarpTelegramFlow): AutoCloseable =
        (activeGuardLease ?: throw WindowsEgressGuardException("A Windows WARP Telegram route lease is not active"))
            .permitWarpTelegramFlow(flow)

    fun assertNoActiveWarpTelegramFlows() {
        activeGuardLease?.assertNoActiveWarpTelegramFlows()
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

    /** Adds one socket-scoped underlay permit while the full-tunnel guard remains active. */
    fun permitUnderlayFlow(flow: UnderlayFlow): AutoCloseable {
        val lease = activeGuardLease
            ?: throw WindowsEgressGuardException("A Windows underlay flow requires an active egress guard")
        return lease.permitUnderlayFlow(flow)
    }

    fun permitWarpTelegramFlow(flow: WarpTelegramFlow): AutoCloseable {
        val lease = activeGuardLease
            ?: throw WindowsEgressGuardException("A WARP Telegram flow requires an active egress guard")
        return lease.permitWarpTelegramFlow(flow)
    }

    fun underlayInterfaceIndex(): Int {
        val interfaceIndex = activeGuardLease?.underlayInterfaceIndex
            ?: throw WindowsEgressGuardException("A Windows underlay flow requires an active egress guard")
        if (interfaceIndex <= 0) {
            throw WindowsEgressGuardException("Windows TGWSS requires a verified IPv4 upstream interface")
        }
        return interfaceIndex
    }

    internal fun installDifferentialBlockForTest(remoteAddress: String): TestFlowFilterLease {
        require(System.getProperty("os.name").startsWith("Windows", ignoreCase = true))
        val address = RouteInputs.ip(remoteAddress)
        require(address.family == 4 && isGlobalUnicast(address.literal))
        val engine = WfpEngine(dynamicSession = true)
        val spec = FilterSpec(
            UUID.randomUUID(),
            layerTransportOutboundV4,
            "temporary exact Telegram test block",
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
        try {
            engine.addFilters(listOf(spec), provider = null, subLayer = testUniversalSubLayerKey)
            return TestFlowFilterLease(engine, spec.key.toString())
        } catch (failure: Throwable) {
            runCatching { engine.close() }.onFailure(failure::addSuppressed)
            throw failure
        }
    }

    internal fun permitUnderlayFlowForTest(flow: UnderlayFlow): TestFlowFilterLease {
        require(System.getProperty("os.name").startsWith("Windows", ignoreCase = true))
        flow.validate(tunnelInterfaceIndex = 0)
        flow.validatePhysicalInterface()
        val engine = WfpEngine(dynamicSession = true)
        val spec = buildUnderlayFlowPermit(tunnelInterfaceIndex = 0, flow = flow)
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

    private fun validateRequest(
        tunnelInterfaceIndex: Int,
        bypassEndpoints: List<BypassEndpoint>,
        ownedRoutes: List<OwnedRoute>,
        protectedNetworks: List<String>,
        warpTelegramEndpoints: List<WarpTelegramEndpoint>,
    ) {
        require(tunnelInterfaceIndex > 0) { "Invalid Windows tunnel interface index" }
        require(bypassEndpoints.isNotEmpty()) { "Windows WFP guard requires explicit upstream endpoint bypasses" }
        require(bypassEndpoints.size <= MAX_FILTERS / 2) { "Too many Windows upstream endpoint bypasses" }
        require(ownedRoutes.size <= MAX_ROUTES) { "Too many Windows routes for crash recovery metadata" }
        require(protectedNetworks.size <= MAX_FILTERS / 2) { "Too many protected Windows route prefixes" }
        require(warpTelegramEndpoints.size <= MAX_FILTERS / 2) { "Too many WARP Telegram endpoint routes" }
        protectedNetworks.forEach { prefix ->
            val network = RouteInputs.network(prefix)
            require(network.prefix == prefix) { "Protected WFP route prefix must be canonical" }
        }

        val normalizedBypasses = bypassEndpoints.map { endpoint ->
            val address = RouteInputs.ip(endpoint.address)
            require(address.literal == endpoint.address) { "WFP endpoint address must be canonical numeric IP" }
            require(endpoint.interfaceIndex > 0 && endpoint.interfaceIndex != tunnelInterfaceIndex) {
                "WFP endpoint must use a physical upstream interface"
            }
            require(endpoint.hardwareInterface) { "WFP endpoint upstream interface is not verified as hardware-backed" }
            "${address.family}:${address.literal}:${endpoint.interfaceIndex}"
        }
        require(normalizedBypasses.size == normalizedBypasses.distinct().size) {
            "Duplicate Windows WFP endpoint/interface bypass"
        }
        val normalizedWarpEndpoints = warpTelegramEndpoints.map { endpoint ->
            val address = RouteInputs.ip(endpoint.address)
            require(address.literal == endpoint.address && address.family == 4 &&
                endpoint.interfaceIndex > 0 && endpoint.interfaceIndex != tunnelInterfaceIndex &&
                ru.ozero.desktop.engines.tgwss.TelegramDestination.resolve(address.literal, 443) != null
            ) { "WFP WARP Telegram endpoint is invalid" }
            "${address.literal}:${endpoint.interfaceIndex}"
        }
        require(normalizedWarpEndpoints.size == normalizedWarpEndpoints.distinct().size) {
            "Duplicate WFP WARP Telegram endpoint/interface route"
        }

        validateWarpTelegramEndpoints(tunnelInterfaceIndex, warpTelegramEndpoints)

        val normalizedWarpEndpoints = warpTelegramEndpoints.map { endpoint ->
            val address = RouteInputs.ip(endpoint.address)
            require(address.literal == endpoint.address && address.family == 4) {
                "WARP Telegram endpoint must be a canonical IPv4 literal"
            }
            require(TelegramDestination.resolve(address.literal, 443) != null) {
                "WARP Telegram endpoint is outside the allowlist"
            }
            require(endpoint.interfaceIndex > 0 && endpoint.interfaceIndex != tunnelInterfaceIndex) {
                "WARP Telegram endpoint must use a separate adapter"
            }
            "${address.literal}:${endpoint.interfaceIndex}"
        }
        require(normalizedWarpEndpoints.size == normalizedWarpEndpoints.distinct().size) {
            "Duplicate WARP Telegram endpoint/interface route"
        }

        val normalizedWarpEndpoints = warpTelegramEndpoints.map { endpoint ->
            val address = RouteInputs.ip(endpoint.address)
            require(address.literal == endpoint.address && address.family == 4) {
                "WARP Telegram endpoint must be a canonical IPv4 literal"
            }
            require(TelegramDestination.resolve(address.literal, 443) != null) {
                "WARP Telegram endpoint is outside the allowlist"
            }
            require(endpoint.interfaceIndex > 0 && endpoint.interfaceIndex != tunnelInterfaceIndex) {
                "WARP Telegram endpoint must use a separate adapter"
            }
            "${address.literal}:${endpoint.interfaceIndex}"
        }
        require(normalizedWarpEndpoints.size == normalizedWarpEndpoints.distinct().size) {
            "Duplicate WARP Telegram endpoint/interface route"
        }

        ownedRoutes.forEach { route ->
            val network = RouteInputs.network(route.destinationPrefix)
            val nextHop = RouteInputs.ip(route.nextHop)
            require(network.prefix == route.destinationPrefix) { "Recovery route prefix must be canonical" }
            require(route.interfaceIndex > 0 && route.routeMetric >= 0) { "Invalid owned route recovery tuple" }
            require(network.address.family == nextHop.family) { "Owned route recovery tuple has mixed IP families" }
        }
    }

    private fun validateWarpTelegramEndpoints(
        tunnelInterfaceIndex: Int,
        warpTelegramEndpoints: List<WarpTelegramEndpoint>,
    ) {
        require(tunnelInterfaceIndex > 0) { "Invalid Windows tunnel interface index" }
        val normalizedWarpEndpoints = warpTelegramEndpoints.map { endpoint ->
            val address = RouteInputs.ip(endpoint.address)
            require(address.literal == endpoint.address && address.family == 4) {
                "WARP Telegram endpoint must be a canonical IPv4 literal"
            }
            require(TelegramDestination.resolve(address.literal, 443) != null) {
                "WARP Telegram endpoint is outside the allowlist"
            }
            require(endpoint.interfaceIndex > 0) {
                "WARP Telegram endpoint route must use a valid WARP adapter"
            }
            "${address.literal}:${endpoint.interfaceIndex}"
        }
        require(normalizedWarpEndpoints.size == normalizedWarpEndpoints.distinct().size) {
            "Duplicate WARP Telegram endpoint/interface route"
        }
        require(warpTelegramEndpoints.map(WarpTelegramEndpoint::interfaceIndex).distinct().size <= 1) {
            "WARP Telegram endpoints must use one selected adapter"
        }
    }

    internal fun validateWarpTelegramEndpointsForTest(
        tunnelInterfaceIndex: Int,
        endpoints: List<WarpTelegramEndpoint>,
    ) = validateWarpTelegramEndpoints(tunnelInterfaceIndex, endpoints)

    private fun recoverPreviousLease(engine: WfpEngine, recoverRoute: (OwnedRoute) -> Unit) {
        val previous = engine.readMarker()
        if (previous == null) {
            if (engine.providerExists() && engine.hasProviderFilters()) {
                throw WindowsEgressGuardException(
                    "Ozero WFP filters exist without a recovery marker; keeping them installed for fail-closed recovery",
                )
            }
            return
        }

        previous.routes.asReversed().forEach(recoverRoute)
        engine.deleteFilters(previous.filterKeys.map { Guid.from(it) })
    }

    private fun ensureProviderAndSublayer(engine: WfpEngine) {
        engine.transaction {
            if (!providerExists(engine)) {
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
            if (!sublayerExists(engine)) {
                val sublayer = WfpSublayer()
                sublayer.subLayerKey = subLayerKey
                val display = displayData("Ozero full-tunnel egress guard", "Persistent egress guard filter sublayer")
                sublayer.displayData = display.value
                sublayer.flags = FWPM_SUBLAYER_FLAG_PERSISTENT
                sublayer.providerKey = providerKey.pointer
                sublayer.providerData = ByteBlob()
                sublayer.weight = SUBLAYER_WEIGHT.toShort()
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

    private fun providerExists(engine: WfpEngine): Boolean =
        engine.providerExists()

    private fun sublayerExists(engine: WfpEngine): Boolean =
        engine.sublayerExists()

    private fun buildFilters(
        tunnelInterfaceIndex: Int,
        permittedEgressInterfaceIndices: List<Int>,
        bypassEndpoints: List<BypassEndpoint>,
        protectedNetworks: List<String>,
        warpTelegramEndpoints: List<WarpTelegramEndpoint>,
        luidFor: (Int) -> Long = ::interfaceLuid,
    ): List<FilterSpec> {
        val tunnelLuid = luidFor(tunnelInterfaceIndex)
        val filters = mutableListOf<FilterSpec>()

        for (family in listOf(4, 6)) {
            val layer = if (family == 4) layerOutboundV4 else layerOutboundV6
            val transportLayer = if (family == 4) layerTransportOutboundV4 else layerTransportOutboundV6
            filters += FilterSpec(
                UUID.randomUUID(),
                layer,
                "permit tunnel IPv$family",
                FWP_ACTION_PERMIT,
                FWP_UINT8,
                0xFF,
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
                    0xFF,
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
                0xFF,
                FWPM_FILTER_FLAG_PERSISTENT,
                listOf(loopbackCondition(FWP_MATCH_FLAGS_ALL_SET)),
            )
            filters += FilterSpec(
                UUID.randomUUID(),
                transportLayer,
                "permit tunnel TCP/UDP IPv$family",
                FWP_ACTION_PERMIT,
                FWP_UINT8,
                0xFF,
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
                    0xFF,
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
                0xFF,
                FWPM_FILTER_FLAG_PERSISTENT,
                listOf(loopbackCondition(FWP_MATCH_FLAGS_ALL_SET)),
            )
        }

        warpTelegramEndpoints.forEach { endpoint ->
            val address = RouteInputs.ip(endpoint.address)
            filters += FilterSpec(
                UUID.randomUUID(),
                layerTransportOutboundV4,
                "block unleased Telegram TCP on WARP interface ${endpoint.interfaceIndex}",
                FWP_ACTION_BLOCK,
                FWP_UINT8,
                1,
                FWPM_FILTER_FLAG_PERSISTENT or FWPM_FILTER_FLAG_CLEAR_ACTION_RIGHT,
                listOf(
                    interfaceCondition(luidFor(endpoint.interfaceIndex), FWP_MATCH_EQUAL),
                    remoteAddressCondition(address.literal),
                    protocolCondition(IPPROTO_TCP, FWP_MATCH_EQUAL),
                ),
            )
        }

        warpTelegramEndpoints.forEach { endpoint ->
            val address = RouteInputs.ip(endpoint.address)
            require(address.literal == endpoint.address && address.family == 4 &&
                endpoint.interfaceIndex > 0 && endpoint.interfaceIndex != tunnelInterfaceIndex &&
                ru.ozero.desktop.engines.tgwss.TelegramDestination.resolve(address.literal, 443) != null
            ) { "WARP TGWSS block must use an allowlisted Telegram IPv4 endpoint" }
            filters += FilterSpec(
                UUID.randomUUID(),
                layerTransportOutboundV4,
                "block unleased Telegram TCP on WARP interface ${endpoint.interfaceIndex}",
                FWP_ACTION_BLOCK,
                FWP_UINT8,
                1,
                FWPM_FILTER_FLAG_PERSISTENT or FWPM_FILTER_FLAG_CLEAR_ACTION_RIGHT,
                listOf(
                    interfaceCondition(luidFor(endpoint.interfaceIndex), FWP_MATCH_EQUAL),
                    remoteAddressCondition(address.literal),
                    protocolCondition(IPPROTO_TCP, FWP_MATCH_EQUAL),
                ),
            )
        }

        for (endpoint in bypassEndpoints) {
            val address = RouteInputs.ip(endpoint.address)
            val layer = if (address.family == 4) layerOutboundV4 else layerOutboundV6
            filters += FilterSpec(
                UUID.randomUUID(),
                layer,
                "permit upstream ${address.literal} on interface ${endpoint.interfaceIndex}",
                FWP_ACTION_PERMIT,
                FWP_UINT8,
                0xFF,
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
                0xFF,
                FWPM_FILTER_FLAG_PERSISTENT,
                listOf(
                    interfaceCondition(luidFor(endpoint.interfaceIndex), FWP_MATCH_EQUAL),
                    remoteAddressCondition(address.literal),
                ),
            )
        }

        if (protectedNetworks.isEmpty()) {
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
        } else {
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
        return filters
    }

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

    private fun markerFilter(recovery: String): FilterSpec = FilterSpec(
        markerFilterKey.asUuid(),
        layerOutboundV4,
        "Ozero persistent full-tunnel guard recovery marker",
        FWP_ACTION_BLOCK,
        FWP_UINT8,
        1,
        FWPM_FILTER_FLAG_PERSISTENT or FWPM_FILTER_FLAG_DISABLED,
        emptyList(),
        descriptionOverride = RECOVERY_PREFIX + recovery,
    )

    internal interface TestWfpLease : AutoCloseable {
        val filterKeys: List<String>
    }

    private class TestWfpLeaseImpl(
        override val filterKeys: List<String>,
        private val engine: WfpEngine,
    ) : TestWfpLease {
        override fun close() = engine.close()
    }

    private fun interfaceLuid(interfaceIndex: Int): Long {
        require(interfaceIndex > 0) { "Invalid network interface index" }
        val library = try {
            NativeLibrary.getInstance("iphlpapi")
        } catch (failure: Throwable) {
            throw WindowsEgressGuardException("Could not load iphlpapi.dll", failure)
        }
        val luidMemory = Memory(java.lang.Long.BYTES.toLong())
        luidMemory.clear()
        val status = library.getFunction("ConvertInterfaceIndexToLuid", Function.ALT_CONVENTION)
            .invokeInt(arrayOf(interfaceIndex, luidMemory))
        if (status != 0) throw WindowsEgressGuardException("ConvertInterfaceIndexToLuid failed with status $status")
        val luid = luidMemory.getLong(0L)
        if (luid == 0L) throw WindowsEgressGuardException("Windows returned an empty interface LUID")
        return luid
    }

    private fun interfaceCondition(luid: Long, matchType: Int): ConditionSpec {
        val valueMemory = Memory(java.lang.Long.BYTES.toLong()).also { it.setLong(0L, luid) }
        return ConditionSpec(
            conditionLocalInterface,
            matchType,
            FWP_UINT64,
            pointerValue(valueMemory),
            listOf(valueMemory),
        )
    }

    private fun loopbackCondition(matchType: Int): ConditionSpec = ConditionSpec(
        conditionFlags,
        matchType,
        FWP_UINT32,
        uint32Value(FWP_CONDITION_FLAG_IS_LOOPBACK),
        emptyList(),
    )

    private fun remoteAddressCondition(value: String): ConditionSpec {
        return addressCondition(conditionRemoteAddress, value)
    }

    private fun localAddressCondition(value: String): ConditionSpec =
        addressCondition(conditionLocalAddress, value)

    private fun addressCondition(field: Guid, value: String): ConditionSpec {
        val bytes = RouteInputs.ip(value).let { java.net.InetAddress.getByName(it.literal).address }
        return if (bytes.size == 4) {
            val address = V4AddressMask()
            address.address = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).int
            address.mask = -1
            address.write()
            ConditionSpec(
                field,
                FWP_MATCH_EQUAL,
                FWP_V4_ADDR_MASK,
                pointerValue(address.pointer),
                listOf(address),
            )
        } else {
            val address = V6AddressMask()
            address.address = bytes
            address.prefixLength = 128.toByte()
            address.write()
            ConditionSpec(
                field,
                FWP_MATCH_EQUAL,
                FWP_V6_ADDR_MASK,
                pointerValue(address.pointer),
                listOf(address),
            )
        }
    }

    private fun protocolCondition(protocol: Int, matchType: Int): ConditionSpec =
        ConditionSpec(conditionProtocol, matchType, FWP_UINT8, uint8Value(protocol), emptyList())

    private fun portCondition(field: Guid, port: Int): ConditionSpec {
        require(port in 1..65_535) { "WFP flow port is invalid" }
        return ConditionSpec(field, FWP_MATCH_EQUAL, FWP_UINT16, uint16Value(port), emptyList())
    }

    private fun isGlobalUnicast(value: String): Boolean {
        val address = java.net.InetAddress.getByName(value)
        val bytes = address.address
        if (bytes.size == 16) {
            val first = bytes[0].toInt() and 0xFF
            return first and 0xE0 == 0x20 &&
                !(
                    bytes[0] == 0x20.toByte() &&
                        bytes[1] == 0x01.toByte() &&
                        bytes[2] == 0x0D.toByte() &&
                        bytes[3] == 0xB8.toByte()
                    )
        }
        return listOf(
            "0.0.0.0/8",
            "10.0.0.0/8",
            "100.64.0.0/10",
            "127.0.0.0/8",
            "169.254.0.0/16",
            "172.16.0.0/12",
            "192.0.0.0/24",
            "192.0.2.0/24",
            "192.88.99.0/24",
            "192.168.0.0/16",
            "198.18.0.0/15",
            "198.51.100.0/24",
            "203.0.113.0/24",
            "224.0.0.0/4",
            "240.0.0.0/4",
        ).none { prefix -> matchesPrefix(bytes, prefix) }
    }

    private fun matchesPrefix(addressBytes: ByteArray, prefix: String): Boolean {
        val network = RouteInputs.network(prefix)
        if (network.address.family != if (addressBytes.size == 4) 4 else 6) return false
        val networkBytes = java.net.InetAddress.getByName(network.address.literal).address
        val prefixLength = network.prefix.substringAfter('/').toInt()
        val wholeBytes = prefixLength / Byte.SIZE_BITS
        val remainingBits = prefixLength % Byte.SIZE_BITS
        for (index in 0 until wholeBytes) {
            if (addressBytes[index] != networkBytes[index]) return false
        }
        if (remainingBits == 0) return true
        val mask = (0xFF shl (Byte.SIZE_BITS - remainingBits)) and 0xFF
        return (addressBytes[wholeBytes].toInt() and mask) == (networkBytes[wholeBytes].toInt() and mask)
    }

    internal fun buildUnderlayFlowPermit(
        tunnelInterfaceIndex: Int,
        flow: UnderlayFlow,
        interfaceLuid: Long? = null,
    ): FilterSpec {
        flow.validate(tunnelInterfaceIndex)
        val remote = RouteInputs.ip(flow.remoteAddress)
        val layer = if (remote.family == 4) layerTransportOutboundV4 else layerTransportOutboundV6
        return FilterSpec(
            UUID.randomUUID(),
            layer,
            "permit one scoped TCP underlay flow",
            FWP_ACTION_PERMIT,
            FWP_UINT8,
            0xFF,
            // A lower-weight full-tunnel block clears the action right. This permit is
            // safe to terminate arbitration only because every socket tuple condition
            // below is mandatory and validated before the filter is installed.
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
        require(remote.family == 4 && TelegramDestination.resolve(remote.literal, 443) != null)
        require(flow.remotePort == 443 && flow.protocol == IPPROTO_TCP)
        return FilterSpec(
            UUID.randomUUID(),
            layerTransportOutboundV4,
            "permit one scoped WARP Telegram TCP flow",
            FWP_ACTION_PERMIT,
            FWP_UINT8,
            0xFF,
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
    ) = validateWarpTelegramFlow(flow, plannedInterfaces, interfaceName, localAddresses)

    internal fun buildWarpTelegramFlowPermitForTest(flow: WarpTelegramFlow, interfaceLuid: Long): FilterSpec =
        buildWarpTelegramFlowPermit(flow, interfaceLuid)

    private fun validateWarpTelegramFlow(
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
        require(TelegramDestination.resolve(remote.literal, 443) != null)
        require(localAddresses.any { it == local.literal })
    }

    private fun validateWarpTelegramFlow(flow: WarpTelegramFlow, plannedInterfaces: Map<String, Int>) {
        val networkInterface = java.net.NetworkInterface.getByName(flow.interfaceName)
            ?: throw IllegalArgumentException("WARP Telegram interface does not exist")
        require(networkInterface.index == flow.interfaceIndex && networkInterface.isUp) {
            "WARP Telegram flow interface identity changed"
        }
        val localAddresses = networkInterface.inetAddresses.asSequence().map {
            it.hostAddress.substringBefore('%')
        }.toSet()
        validateWarpTelegramFlow(flow, plannedInterfaces, networkInterface.name, localAddresses)
    }

    private fun remoteNetworkCondition(value: String): ConditionSpec {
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
            spec.address = ByteBuffer.wrap(address).order(ByteOrder.LITTLE_ENDIAN).int
            spec.mask = ByteBuffer.wrap(maskBytes).order(ByteOrder.LITTLE_ENDIAN).int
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

    private fun pointerValue(pointer: Pointer): ConditionUnion = ConditionUnion().apply {
        setType("pointer")
        this.pointer = pointer
        write()
    }

    private fun uint32Value(value: Int): ConditionUnion = ConditionUnion().apply {
        setType("uint32")
        uint32 = value
        write()
    }

    private fun uint8Value(value: Int): ConditionUnion {
        require(value in 0..255)
        return ConditionUnion().apply {
            setType("uint8")
            uint8 = value.toByte()
            write()
        }
    }

    private fun uint16Value(value: Int): ConditionUnion {
        require(value in 0..65_535)
        return ConditionUnion().apply {
            setType("uint16")
            uint16 = value.toShort()
            write()
        }
    }

    private fun acquireGlobalSemaphore(): SemaphoreLease {
        val kernel32 = try {
            NativeLibrary.getInstance("kernel32")
        } catch (failure: Throwable) {
            throw WindowsEgressGuardException("Could not load kernel32.dll for WFP lease coordination", failure)
        }
        val name = wideString(PROCESS_GUARD_MUTEX_NAME)
        val handle = kernel32.getFunction("CreateSemaphoreW", Function.ALT_CONVENTION)
            .invokePointer(arrayOf(null, 1, 1, name))
            ?: throw WindowsEgressGuardException("CreateSemaphoreW could not create the WFP guard lease semaphore")
        val wait = kernel32.getFunction("WaitForSingleObject", Function.ALT_CONVENTION)
            .invokeInt(arrayOf(handle, 0))
        if (wait != WAIT_OBJECT_0) {
            kernel32.getFunction("CloseHandle", Function.ALT_CONVENTION).invokeInt(arrayOf(handle))
            if (wait == WAIT_TIMEOUT) {
                throw WindowsEgressGuardException("Another process already owns the Windows full-tunnel guard")
            }
            throw WindowsEgressGuardException("WaitForSingleObject failed for the Windows guard semaphore: $wait")
        }
        return SemaphoreLease(kernel32, handle)
    }

    private fun wideString(value: String): Memory = Memory((value.length + 1L) * 2L).also {
        it.setWideString(0L, value)
    }

    private data class DisplayDataMemory(val value: DisplayData, val memory: List<Memory>)

    private fun displayData(name: String, description: String): DisplayDataMemory {
        val nameMemory = wideString(name)
        val descriptionMemory = wideString(description)
        return DisplayData().also {
            it.name = nameMemory
            it.description = descriptionMemory
            it.write()
        }.let { DisplayDataMemory(it, listOf(nameMemory, descriptionMemory)) }
    }

    private fun filterStructure(
        spec: FilterSpec,
        filterProvider: Guid? = providerKey,
        filterSubLayer: Guid = subLayerKey,
    ): Pair<WfpFilter, List<Any>> {
        val filter = WfpFilter()
        val nameMemory = wideString("Ozero WFP ${spec.label.take(180)}")
        val descriptionMemory = wideString(spec.descriptionOverride ?: "Owner-scoped persistent egress guard filter")
        val weightMemory = Memory(1L).also { it.setByte(0L, spec.weight.toByte()) }
        val retained = mutableListOf<Any>().apply {
            add(nameMemory)
            add(descriptionMemory)
            add(weightMemory)
            filterProvider?.let(::add)
            add(filterSubLayer)
            add(spec.layer)
        }
        val conditionArray = if (spec.conditions.isEmpty()) {
            null
        } else {
            @Suppress("UNCHECKED_CAST")
            val array = WfpFilterCondition().toArray(spec.conditions.size) as Array<WfpFilterCondition>
            spec.conditions.forEachIndexed { index, condition ->
                array[index].fieldKey = condition.fieldKey
                array[index].matchType = condition.matchType
                array[index].conditionValue.type = condition.type
                array[index].conditionValue.value = condition.value
                array[index].write()
                retained.addAll(condition.retained)
            }
            retained.add(array)
            array
        }

        filter.filterKey = Guid.from(spec.key)
        filter.displayData = DisplayData().also {
            it.name = nameMemory
            it.description = descriptionMemory
        }
        filter.flags = spec.flags
        filter.providerKey = filterProvider?.pointer
        filter.providerData = ByteBlob()
        filter.layerKey = spec.layer
        filter.subLayerKey = filterSubLayer
        filter.weight = WfpValue().also {
            it.type = spec.weightType
            it.value = WfpValueUnion().apply {
                setType("uint8")
                uint8 = spec.weight.toByte()
            }
        }
        filter.numFilterConditions = spec.conditions.size
        filter.filterCondition = conditionArray?.firstOrNull()?.pointer
        filter.action = WfpAction().also { action ->
            action.type = spec.action
            action.value = WfpActionUnion().apply {
                setType("filterType")
                filterType = Guid.NULL
            }
        }
        filter.context = WfpFilterContext().also {
            it.setType("rawContext")
            it.rawContext = 0L
        }
        filter.reserved = null
        filter.filterId = 0L
        filter.effectiveWeight = WfpValue()
        filter.write()
        return filter to retained
    }

    private class GuardLease(
        private val lifecycleLease: WindowsGuardLifecycle.Lease,
        private val tunnelInterfaceIndex: Int,
        val underlayInterfaceIndex: Int,
        private val warpTelegramInterfaces: Map<String, Int>,
    ) : AutoCloseable {
        private var closed = false
        private var filtersRemoved = false
        private val underlayFlowLeases = WindowsScopedFlowLeaseRegistry<UnderlayFlow, WfpEngine>(
            resourceFactory = { WfpEngine(dynamicSession = true) },
            installResource = { engine, flow ->
                ensureProviderAndSublayer(engine)
                engine.addFilters(listOf(buildUnderlayFlowPermit(tunnelInterfaceIndex, flow)))
            },
            pendingCleanupFailureMessage =
            "Could not close a failed Windows WFP underlay session; refusing another socket lease",
        )
        private val warpTelegramFlowLeases = WindowsScopedFlowLeaseRegistry<WarpTelegramFlow, WfpEngine>(
            resourceFactory = { WfpEngine(dynamicSession = true) },
            installResource = { engine, flow ->
                engine.addFilters(listOf(buildWarpTelegramFlowPermit(flow)))
            },
            pendingCleanupFailureMessage =
            "Could not close a failed WARP Telegram WFP session; refusing another socket lease",
        )

        @Synchronized
        fun permitUnderlayFlow(flow: UnderlayFlow): AutoCloseable {
            check(!closed) { "The Windows egress guard is closing" }
            return underlayFlowLeases.acquire(
                flow,
                validate = {
                    it.validate(tunnelInterfaceIndex)
                    it.validatePhysicalInterface()
                },
            )
        }

        @Synchronized
        fun permitWarpTelegramFlow(flow: WarpTelegramFlow): AutoCloseable {
            check(!closed) { "The Windows egress guard is closing" }
            return warpTelegramFlowLeases.acquire(flow) {
                validateWarpTelegramFlow(it, warpTelegramInterfaces)
            }
        }

        @Synchronized
        override fun close() {
            if (closed) return
            underlayFlowLeases.requireNoLiveLeases()
            warpTelegramFlowLeases.requireNoLiveLeases()
            try {
                underlayFlowLeases.closePendingResources()
                warpTelegramFlowLeases.closePendingResources()
                if (!filtersRemoved) {
                    lifecycleLease.close()
                    filtersRemoved = true
                }
                closed = true
                if (activeGuardLease === this) activeGuardLease = null
            } catch (failure: Throwable) {
                if (failure is WindowsEgressGuardException) throw failure
                throw WindowsEgressGuardException("Could not remove the Windows WFP egress guard", failure)
            } finally {
                filtersRemoved = lifecycleLease.isFiltersRemoved
                if (filtersRemoved) activeGuardLease = null
            }
        }
    }

    private class WarpFlowLease(
        val flow: WarpTelegramFlow,
        private val engine: WfpEngine,
        private val onClose: (WarpFlowLease) -> Unit,
    ) : AutoCloseable {
        private var closed = false

        @Synchronized
        override fun close() {
            if (closed) return
            engine.close()
            closed = true
            onClose(this)
        }
    }

    private class SemaphoreLease(
        private val kernel32: NativeLibrary,
        private val handle: Pointer,
    ) : WindowsGuardSemaphore {
        private var closed = false
        override val isClosed: Boolean
            @Synchronized get() = closed

        @Synchronized
        override fun close() {
            if (closed) return
            val released = kernel32.getFunction("ReleaseSemaphore", Function.ALT_CONVENTION)
                .invokeInt(arrayOf(handle, 1, null))
            if (released == 0) {
                kernel32.getFunction("CloseHandle", Function.ALT_CONVENTION).invokeInt(arrayOf(handle))
                closed = true
                throw WindowsEgressGuardException("ReleaseSemaphore failed while releasing the WFP guard lease")
            }
            closed = true
            val closeStatus = kernel32.getFunction("CloseHandle", Function.ALT_CONVENTION).invokeInt(arrayOf(handle))
            if (closeStatus == 0) {
                throw WindowsEgressGuardException("CloseHandle failed while releasing the WFP guard lease")
            }
        }
    }

    private class WfpEngine(
        dynamicSession: Boolean = false,
    ) : AutoCloseable {
        val api = WfpApi()
        val handle: Pointer
        private var closed = false

        init {
            val output = Memory(Native.POINTER_SIZE.toLong())
            output.clear()
            val sessionDisplay = if (dynamicSession) {
                displayData("Ozero socket underlay", "Socket-scoped physical underlay flow")
            } else {
                null
            }
            val session = sessionDisplay?.let { display ->
                WfpSession().also {
                    it.sessionKey = Guid.from(UUID.randomUUID())
                    it.displayData = display.value
                    it.flags = FWPM_SESSION_FLAG_DYNAMIC
                    it.write()
                }
            }
            val status = api.fwpm(
                "FwpmEngineOpen0",
                null,
                RPC_C_AUTHN_WINNT,
                null,
                session?.pointer,
                output,
            )
            Reference.reachabilityFence(sessionDisplay)
            Reference.reachabilityFence(session)
            check("FwpmEngineOpen0", status)
            handle = output.getPointer(0L)
                ?: throw WindowsEgressGuardException("FwpmEngineOpen0 returned an empty engine handle")
        }

        fun providerExists(): Boolean {
            val output = Memory(Native.POINTER_SIZE.toLong())
            output.clear()
            val status = api.fwpm("FwpmProviderGetByKey0", handle, providerKey.pointer, output)
            if (status == 0) {
                val pointer = output.getPointer(0L)
                    ?: throw WindowsEgressGuardException("WFP returned an empty provider record")
                try {
                    val provider = WfpProvider(pointer).also { it.read() }
                    if (provider.providerKey.toString() != providerKey.toString() ||
                        (provider.flags and FWPM_PROVIDER_FLAG_PERSISTENT) == 0
                    ) {
                        throw WindowsEgressGuardException(
                            "Existing Ozero WFP provider is not persistent or has an invalid key",
                        )
                    }
                } finally {
                    free(pointer)
                }
                return true
            }
            if (Integer.toUnsignedLong(status) == FWP_E_PROVIDER_NOT_FOUND) return false
            check("FwpmProviderGetByKey0", status)
            return false
        }

        fun sublayerExists(): Boolean {
            val output = Memory(Native.POINTER_SIZE.toLong())
            output.clear()
            val status = api.fwpm("FwpmSubLayerGetByKey0", handle, subLayerKey.pointer, output)
            if (status == 0) {
                val pointer = output.getPointer(0L)
                    ?: throw WindowsEgressGuardException("WFP returned an empty sublayer record")
                try {
                    val sublayer = WfpSublayer(pointer).also { it.read() }
                    val actualProvider = sublayer.providerKey?.let { Guid(it).also { guid -> guid.read() }.toString() }
                    if (sublayer.subLayerKey.toString() != subLayerKey.toString() ||
                        actualProvider != providerKey.toString() ||
                        (sublayer.flags and FWPM_SUBLAYER_FLAG_PERSISTENT) == 0 ||
                        (sublayer.weight.toInt() and 0xFFFF) != 0xFFFF
                    ) {
                        throw WindowsEgressGuardException(
                            "Existing Ozero WFP sublayer has incompatible ownership or priority",
                        )
                    }
                } finally {
                    free(pointer)
                }
                return true
            }
            if (Integer.toUnsignedLong(status) == FWP_E_SUBLAYER_NOT_FOUND) return false
            check("FwpmSubLayerGetByKey0", status)
            return false
        }

        fun addFilters(
            specs: List<FilterSpec>,
            provider: Guid? = providerKey,
            subLayer: Guid = subLayerKey,
        ) {
            transaction {
                specs.forEach { spec ->
                    val (filter, retained) = filterStructure(spec, provider, subLayer)
                    check("FwpmFilterAdd0", api.fwpm("FwpmFilterAdd0", handle, filter.pointer, null, null))
                    Reference.reachabilityFence(retained)
                    Reference.reachabilityFence(filter)
                }
            }
        }

        fun addDynamicSubLayer(key: Guid, weight: Int) {
            require(weight in 0..0xFFFF) { "WFP sublayer weight is outside the valid range" }
            transaction {
                val sublayer = WfpSublayer()
                sublayer.subLayerKey = key
                val display = displayData("Ozero WARP Telegram test lease", "Temporary tuple arbitration test sublayer")
                sublayer.displayData = display.value
                sublayer.flags = 0
                sublayer.providerKey = null
                sublayer.providerData = ByteBlob()
                sublayer.weight = weight.toShort()
                sublayer.write()
                check("FwpmSubLayerAdd0", api.fwpm("FwpmSubLayerAdd0", handle, sublayer.pointer, null))
                Reference.reachabilityFence(display.memory)
                Reference.reachabilityFence(sublayer)
            }
        }

        fun filterExists(key: Guid): Boolean {
            val output = Memory(Native.POINTER_SIZE.toLong())
            output.clear()
            val status = api.fwpm("FwpmFilterGetByKey0", handle, key.pointer, output)
            if (Integer.toUnsignedLong(status) == FWP_E_FILTER_NOT_FOUND) return false
            check("FwpmFilterGetByKey0", status)
            val pointer = output.getPointer(0L)
                ?: throw WindowsEgressGuardException("WFP returned an empty filter record")
            free(pointer)
            return true
        }

        fun deleteFilters(keys: List<Guid>) {
            require(keys.isNotEmpty() && keys.size <= MAX_FILTERS) { "Invalid WFP recovery filter key count" }
            val uniqueKeys = keys.distinctBy { it.toString() }
            uniqueKeys.forEach(::requireOwnedFilter)
            transaction {
                uniqueKeys.forEach { key ->
                    val status = api.fwpm("FwpmFilterDeleteByKey0", handle, key.pointer)
                    if (status != 0 && Integer.toUnsignedLong(status) != FWP_E_FILTER_NOT_FOUND) {
                        check("FwpmFilterDeleteByKey0", status)
                    }
                }
            }
        }

        fun filterExists(key: Guid): Boolean {
            val output = Memory(Native.POINTER_SIZE.toLong())
            output.clear()
            val status = api.fwpm("FwpmFilterGetByKey0", handle, key.pointer, output)
            if (Integer.toUnsignedLong(status) == FWP_E_FILTER_NOT_FOUND) return false
            check("FwpmFilterGetByKey0", status)
            val pointer = output.getPointer(0L)
                ?: throw WindowsEgressGuardException("WFP returned an empty filter record")
            free(pointer)
            return true
        }

        private fun requireOwnedFilter(key: Guid) {
            val output = Memory(Native.POINTER_SIZE.toLong())
            output.clear()
            val status = api.fwpm("FwpmFilterGetByKey0", handle, key.pointer, output)
            if (Integer.toUnsignedLong(status) == FWP_E_FILTER_NOT_FOUND) return
            check("FwpmFilterGetByKey0", status)
            val pointer = output.getPointer(0L)
                ?: throw WindowsEgressGuardException("WFP returned an empty filter while verifying ownership")
            try {
                val filter = WfpFilter(pointer).also { it.read() }
                val actualProvider = filter.providerKey?.let { Guid(it).also { guid -> guid.read() }.toString() }
                if (filter.filterKey.toString() != key.toString() ||
                    actualProvider != providerKey.toString() ||
                    filter.subLayerKey.toString() != subLayerKey.toString() ||
                    (filter.flags and FWPM_FILTER_FLAG_PERSISTENT) == 0
                ) {
                    throw WindowsEgressGuardException("Refusing to remove a WFP filter not owned by Ozero")
                }
            } finally {
                free(pointer)
            }
        }

        fun readMarker(): RecoveryRecord? {
            val output = Memory(Native.POINTER_SIZE.toLong())
            output.clear()
            val status = api.fwpm("FwpmFilterGetByKey0", handle, markerFilterKey.pointer, output)
            if (status != 0) {
                if (Integer.toUnsignedLong(status) == FWP_E_FILTER_NOT_FOUND) return null
                check("FwpmFilterGetByKey0", status)
            }
            val nativeFilter = output.getPointer(0L)
                ?: throw WindowsEgressGuardException("WFP returned an empty recovery marker")
            try {
                val filter = WfpFilter(nativeFilter).also { it.read() }
                val actualProviderKey = filter.providerKey
                if (actualProviderKey == null ||
                    Guid(actualProviderKey).also { it.read() }.toString() != providerKey.toString()
                ) {
                    throw WindowsEgressGuardException("WFP recovery marker is not owned by Ozero")
                }
                if (filter.subLayerKey.toString() != subLayerKey.toString()) {
                    throw WindowsEgressGuardException("WFP recovery marker belongs to a different sublayer")
                }
                val description = filter.displayData.description
                    ?: throw WindowsEgressGuardException("WFP recovery marker has no recovery metadata")
                return RecoveryRecord.decode(description.getWideString(0L))
            } finally {
                free(nativeFilter)
            }
        }

        fun hasProviderFilters(): Boolean {
            val template = FilterEnumTemplate()
            template.providerKey = providerKey.pointer
            template.layerKey = Guid.NULL
            template.enumType = 0
            template.flags = 0
            template.providerContextTemplate = null
            template.numFilterConditions = 0
            template.filterCondition = null
            template.actionMask = 0
            template.calloutKey = null
            template.write()

            val enumHandleOut = Memory(Native.POINTER_SIZE.toLong())
            enumHandleOut.clear()
            check(
                "FwpmFilterCreateEnumHandle0",
                api.fwpm("FwpmFilterCreateEnumHandle0", handle, template.pointer, enumHandleOut),
            )
            val enumHandle = enumHandleOut.getPointer(0L)
                ?: throw WindowsEgressGuardException("WFP filter enumeration returned an empty handle")
            val filtersOut = Memory(Native.POINTER_SIZE.toLong())
            val countOut = Memory(java.lang.Integer.BYTES.toLong())
            filtersOut.clear()
            countOut.clear()
            var allocated: Pointer? = null
            try {
                check(
                    "FwpmFilterEnum0",
                    api.fwpm("FwpmFilterEnum0", handle, enumHandle, 1, filtersOut, countOut),
                )
                allocated = filtersOut.getPointer(0L)
                return countOut.getInt(0L) > 0
            } finally {
                allocated?.let(::free)
                check("FwpmFilterDestroyEnumHandle0", api.fwpm("FwpmFilterDestroyEnumHandle0", handle, enumHandle))
            }
        }

        fun transaction(block: () -> Unit) {
            check("FwpmTransactionBegin0", api.fwpm("FwpmTransactionBegin0", handle, 0))
            try {
                block()
                check("FwpmTransactionCommit0", api.fwpm("FwpmTransactionCommit0", handle))
            } catch (failure: Throwable) {
                abortTransaction(failure)
                throw failure
            }
        }

        private fun abortTransaction(originalFailure: Throwable) {
            val status = try {
                api.fwpm("FwpmTransactionAbort0", handle)
            } catch (abortFailure: Throwable) {
                originalFailure.addSuppressed(abortFailure)
                return
            }
            if (status != 0) {
                originalFailure.addSuppressed(
                    WindowsEgressGuardException(
                        "WFP transaction abort failed with status 0x${Integer.toHexString(status)}",
                    ),
                )
            }
        }

        fun check(function: String, status: Int) {
            if (status != 0) {
                throw WindowsEgressGuardException(
                    "$function failed with WFP status 0x${Integer.toHexString(status)}",
                )
            }
        }

        private fun free(pointer: Pointer?) {
            if (pointer == null) return
            val pointerToPointer = Memory(Native.POINTER_SIZE.toLong())
            pointerToPointer.setPointer(0L, pointer)
            api.fwpmVoid("FwpmFreeMemory0", pointerToPointer)
        }

        override fun close() {
            if (closed) return
            val status = api.fwpm("FwpmEngineClose0", handle)
            check("FwpmEngineClose0", status)
            closed = true
        }
    }

    private class WfpApi {
        private val library = try {
            NativeLibrary.getInstance("fwpuclnt")
        } catch (failure: Throwable) {
            throw WindowsEgressGuardException("Could not load fwpuclnt.dll", failure)
        }

        fun fwpm(name: String, vararg args: Any?): Int =
            library.getFunction(name, Function.ALT_CONVENTION).invokeInt(args)

        fun fwpmVoid(name: String, vararg args: Any?) {
            library.getFunction(name, Function.ALT_CONVENTION).invokeVoid(args)
        }
    }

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
        val subLayerKey: Guid = Guid.from(SUBLAYER_KEY),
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
        fun encode(): String {
            val json = JSONObject()
                .put("version", 1)
                .put("owner", owner.toString())
                .put("filters", JSONArray(filterKeys))
            val routeArray = JSONArray()
            routes.forEach { route ->
                routeArray.put(
                    JSONObject()
                        .put("prefix", route.destinationPrefix)
                        .put("interfaceIndex", route.interfaceIndex)
                        .put("nextHop", route.nextHop)
                        .put("metric", route.routeMetric),
                )
            }
            json.put("routes", routeArray)
            val bytes = json.toString().toByteArray(StandardCharsets.UTF_8)
            require(bytes.size <= MAX_RECOVERY_BYTES) { "WFP recovery marker is too large" }
            return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        }

        companion object {
            fun decode(description: String): RecoveryRecord {
                if (!description.startsWith(RECOVERY_PREFIX)) {
                    throw WindowsEgressGuardException("WFP recovery marker has an unknown format")
                }
                val encoded = description.substring(RECOVERY_PREFIX.length)
                val bytes = try {
                    Base64.getUrlDecoder().decode(encoded)
                } catch (failure: IllegalArgumentException) {
                    throw WindowsEgressGuardException("WFP recovery marker is not valid base64", failure)
                }
                if (bytes.isEmpty() || bytes.size > MAX_RECOVERY_BYTES) {
                    throw WindowsEgressGuardException("WFP recovery marker has an invalid size")
                }
                val json = try {
                    JSONObject(String(bytes, StandardCharsets.UTF_8))
                } catch (failure: Throwable) {
                    throw WindowsEgressGuardException("WFP recovery marker is not valid JSON", failure)
                }
                if (json.optInt("version", -1) != 1) {
                    throw WindowsEgressGuardException("WFP recovery marker version is unsupported")
                }
                val owner = runCatching { UUID.fromString(json.getString("owner")) }.getOrElse {
                    throw WindowsEgressGuardException("WFP recovery marker owner is invalid", it)
                }
                val filterArray = json.optJSONArray("filters")
                    ?: throw WindowsEgressGuardException("WFP recovery marker filter list is missing")
                if (filterArray.length() !in 1..MAX_FILTERS) {
                    throw WindowsEgressGuardException("WFP recovery marker filter list has an invalid size")
                }
                val filters = (0 until filterArray.length()).map { index ->
                    runCatching { UUID.fromString(filterArray.getString(index)).toString() }.getOrElse {
                        throw WindowsEgressGuardException("WFP recovery marker contains an invalid filter key", it)
                    }
                }
                if (markerFilterKey.toString() !in filters || filters.size != filters.distinct().size) {
                    throw WindowsEgressGuardException("WFP recovery marker filter ownership is invalid")
                }
                val routeArray = json.optJSONArray("routes")
                    ?: throw WindowsEgressGuardException("WFP recovery marker route list is missing")
                if (routeArray.length() > MAX_ROUTES) {
                    throw WindowsEgressGuardException("WFP recovery marker route list is too large")
                }
                val routes = (0 until routeArray.length()).map { index ->
                    val route = routeArray.getJSONObject(index)
                    val tuple = OwnedRoute(
                        route.getString("prefix"),
                        route.getInt("interfaceIndex"),
                        route.getString("nextHop"),
                        route.getInt("metric"),
                    )
                    val network = RouteInputs.network(tuple.destinationPrefix)
                    require(network.prefix == tuple.destinationPrefix)
                    require(tuple.interfaceIndex > 0 && tuple.routeMetric >= 0)
                    require(RouteInputs.ip(tuple.nextHop).family == network.address.family)
                    tuple
                }
                return RecoveryRecord(owner, filters, routes)
            }
        }
    }

    @Structure.FieldOrder("data1", "data2", "data3", "data4")
    internal class Guid : Structure {
        @JvmField var data1: Int = 0

        @JvmField var data2: Short = 0

        @JvmField var data3: Short = 0

        @JvmField var data4: ByteArray = ByteArray(8)

        constructor() : super()
        constructor(pointer: Pointer) : super(pointer)


        fun asUuid(): UUID {
            val most = ((data1.toLong() and 0xFFFFFFFFL) shl 32) or
                ((data2.toLong() and 0xFFFFL) shl 16) or (data3.toLong() and 0xFFFFL)
            var least = 0L
            data4.forEach { least = (least shl 8) or (it.toLong() and 0xFFL) }
            return UUID(most, least)
        }

        override fun toString(): String = asUuid().toString()

        companion object {
            val NULL: Guid
                get() = from("00000000-0000-0000-0000-000000000000")
            fun from(value: String): Guid = from(UUID.fromString(value))
            fun from(value: UUID): Guid {
                val guid = Guid()
                guid.data1 = (value.mostSignificantBits ushr 32).toInt()
                guid.data2 = (value.mostSignificantBits ushr 16).toShort()
                guid.data3 = value.mostSignificantBits.toShort()
                guid.data4 = ByteArray(8) { index ->
                    (value.leastSignificantBits ushr (56 - index * 8)).toByte()
                }
                guid.write()
                return guid
            }
        }
    }

    @Structure.FieldOrder(
        "sessionKey",
        "displayData",
        "flags",
        "txnWaitTimeoutInMSec",
        "processId",
        "sid",
        "username",
        "kernelMode",
    )
    internal class WfpSession : Structure() {
        @JvmField var sessionKey: Guid = Guid.NULL

        @JvmField var displayData: DisplayData = DisplayData()

        @JvmField var flags: Int = 0

        @JvmField var txnWaitTimeoutInMSec: Int = 0

        @JvmField var processId: Int = 0

        @JvmField var sid: Pointer? = null

        @JvmField var username: Pointer? = null

        @JvmField var kernelMode: Int = 0
    }

    @Structure.FieldOrder("name", "description")
    internal class DisplayData : Structure() {
        @JvmField var name: Pointer? = null

        @JvmField var description: Pointer? = null
    }

    @Structure.FieldOrder("sessionKey", "displayData", "flags", "txnWaitTimeoutInMSec")
    private class WfpSession : Structure() {
        @JvmField var sessionKey: Guid = Guid.NULL
        @JvmField var displayData: DisplayData = DisplayData()
        @JvmField var flags: Int = 0
        @JvmField var txnWaitTimeoutInMSec: Int = 0
    }

    @Structure.FieldOrder("size", "data")
    internal class ByteBlob : Structure {
        @JvmField var size: Int = 0

        @JvmField var data: Pointer? = null

        constructor() : super()
        constructor(pointer: Pointer) : super(pointer)
    }

    @Structure.FieldOrder("type", "value")
    internal class WfpValue : Structure() {
        @JvmField var type: Int = FWP_EMPTY

        @JvmField var value: WfpValueUnion = WfpValueUnion()
    }

    @Structure.FieldOrder("uint8", "uint16", "uint32", "pointer")
    internal class WfpValueUnion : Union() {
        @JvmField var uint8: Byte = 0

        @JvmField var uint16: Short = 0

        @JvmField var uint32: Int = 0

        @JvmField var pointer: Pointer? = null
    }

    @Structure.FieldOrder("type", "value")
    internal class WfpConditionValue : Structure() {
        @JvmField var type: Int = FWP_EMPTY

        @JvmField var value: ConditionUnion = ConditionUnion()
    }

    @Structure.FieldOrder("uint8", "uint16", "uint32", "pointer")
    internal class ConditionUnion : Union() {
        @JvmField var uint8: Byte = 0

        @JvmField var uint16: Short = 0

        @JvmField var uint32: Int = 0

        @JvmField var pointer: Pointer? = null
    }

    @Structure.FieldOrder("fieldKey", "matchType", "conditionValue")
    internal class WfpFilterCondition : Structure() {
        @JvmField var fieldKey: Guid = Guid.NULL

        @JvmField var matchType: Int = FWP_MATCH_EQUAL

        @JvmField var conditionValue: WfpConditionValue = WfpConditionValue()
    }

    @Structure.FieldOrder("address", "mask")
    internal class V4AddressMask : Structure() {
        @JvmField var address: Int = 0

        @JvmField var mask: Int = 0
    }

    @Structure.FieldOrder("address", "prefixLength")
    internal class V6AddressMask : Structure() {
        @JvmField var address: ByteArray = ByteArray(16)

        @JvmField var prefixLength: Byte = 0
    }

    @Structure.FieldOrder("type", "value")
    internal class WfpAction : Structure() {
        @JvmField var type: Int = FWP_ACTION_BLOCK

        @JvmField var value: WfpActionUnion = WfpActionUnion()
    }

    @Structure.FieldOrder("filterType", "calloutKey")
    internal class WfpActionUnion : Union() {
        @JvmField var filterType: Guid = Guid.NULL

        @JvmField var calloutKey: Guid = Guid.NULL
    }

    @Structure.FieldOrder("rawContext", "providerContextKey")
    internal class WfpFilterContext : Union() {
        @JvmField var rawContext: Long = 0L

        @JvmField var providerContextKey: Guid = Guid.NULL
    }

    @Structure.FieldOrder(
        "filterKey",
        "displayData",
        "flags",
        "providerKey",
        "providerData",
        "layerKey",
        "subLayerKey",
        "weight",
        "numFilterConditions",
        "filterCondition",
        "action",
        "context",
        "reserved",
        "filterId",
        "effectiveWeight",
    )
    internal class WfpFilter : Structure {
        @JvmField var filterKey: Guid = Guid.NULL

        @JvmField var displayData: DisplayData = DisplayData()

        @JvmField var flags: Int = 0

        @JvmField var providerKey: Pointer? = null

        @JvmField var providerData: ByteBlob = ByteBlob()

        @JvmField var layerKey: Guid = Guid.NULL

        @JvmField var subLayerKey: Guid = Guid.NULL

        @JvmField var weight: WfpValue = WfpValue()

        @JvmField var numFilterConditions: Int = 0

        @JvmField var filterCondition: Pointer? = null

        @JvmField var action: WfpAction = WfpAction()

        @JvmField var context: WfpFilterContext = WfpFilterContext()

        @JvmField var reserved: Pointer? = null

        @JvmField var filterId: Long = 0L

        @JvmField var effectiveWeight: WfpValue = WfpValue()

        constructor() : super()
        constructor(pointer: Pointer) : super(pointer)
    }

    @Structure.FieldOrder("providerKey", "displayData", "flags", "providerData", "serviceName")
    internal class WfpProvider : Structure {
        @JvmField var providerKey: Guid = Guid.NULL

        @JvmField var displayData: DisplayData = DisplayData()

        @JvmField var flags: Int = 0

        @JvmField var providerData: ByteBlob = ByteBlob()

        @JvmField var serviceName: Pointer? = null

        constructor() : super()
        constructor(pointer: Pointer) : super(pointer)
    }

    @Structure.FieldOrder("subLayerKey", "displayData", "flags", "providerKey", "providerData", "weight")
    internal class WfpSublayer : Structure {
        @JvmField var subLayerKey: Guid = Guid.NULL

        @JvmField var displayData: DisplayData = DisplayData()

        @JvmField var flags: Int = 0

        @JvmField var providerKey: Pointer? = null

        @JvmField var providerData: ByteBlob = ByteBlob()

        @JvmField var weight: Short = 0

        constructor() : super()
        constructor(pointer: Pointer) : super(pointer)
    }

    @Structure.FieldOrder(
        "providerKey",
        "layerKey",
        "enumType",
        "flags",
        "providerContextTemplate",
        "numFilterConditions",
        "filterCondition",
        "actionMask",
        "calloutKey",
    )
    internal class FilterEnumTemplate : Structure() {
        @JvmField var providerKey: Pointer? = null

        @JvmField var layerKey: Guid = Guid.NULL

        @JvmField var enumType: Int = 0

        @JvmField var flags: Int = 0

        @JvmField var providerContextTemplate: Pointer? = null

        @JvmField var numFilterConditions: Int = 0

        @JvmField var filterCondition: Pointer? = null

        @JvmField var actionMask: Int = 0

        @JvmField var calloutKey: Pointer? = null
    }

    private const val WAIT_OBJECT_0 = 0
    private const val WAIT_TIMEOUT = 0x102
}

internal class WindowsEgressGuardException(
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

internal class WindowsScopedFlowLeaseRegistry<Flow, Resource : AutoCloseable>(
    private val resourceFactory: () -> Resource,
    private val installResource: (Resource, Flow) -> Unit,
    private val pendingCleanupFailureMessage: String,
) {
    private val activeLeases = mutableMapOf<Flow, ResourceLease>()
    private val pendingResourceCleanup = mutableSetOf<Resource>()

    @Synchronized
    fun acquire(flow: Flow, validate: (Flow) -> Unit = {}): AutoCloseable {
        closePendingResources()
        validate(flow)
        check(flow !in activeLeases) { "This scoped socket tuple already has a live WFP lease" }
        val resource = resourceFactory()
        try {
            installResource(resource, flow)
        } catch (failure: Throwable) {
            try {
                resource.close()
            } catch (cleanupFailure: Throwable) {
                pendingResourceCleanup += resource
                failure.addSuppressed(cleanupFailure)
            }
            throw failure
        }
        return ResourceLease(resource) {
            synchronized(this) { activeLeases.remove(flow) }
        }.also { activeLeases[flow] = it }
    }

    @Synchronized
    fun closePendingResources() {
        val failures = mutableListOf<Throwable>()
        pendingResourceCleanup.toList().forEach { resource ->
            try {
                resource.close()
                pendingResourceCleanup.remove(resource)
            } catch (failure: Throwable) {
                failures += failure
            }
        }
        if (failures.isNotEmpty()) {
            throw WindowsEgressGuardException(
                pendingCleanupFailureMessage,
                failures.first().also { first -> failures.drop(1).forEach(first::addSuppressed) },
            )
        }
    }

    @Synchronized
    fun requireNoLiveLeases() {
        check(activeLeases.isEmpty()) { "Windows WFP guard cannot close while scoped socket flows are active" }
    }

    private inner class ResourceLease(
        private val resource: Resource,
        private val onClose: () -> Unit,
    ) : AutoCloseable {
        private var closed = false

        @Synchronized
        override fun close() {
            if (closed) return
            resource.close()
            closed = true
            onClose()
        }
    }
}
