package ru.ozero.desktop.vpn.routing

import ru.ozero.desktop.engines.warp.isScopedWarpTargetAddress
import ru.ozero.enginescore.PortableNetwork

/** Versioned, validated route input shared by the Linux helper and Windows backend. */
data class RoutePlan(
    val interfaceName: String,
    val addresses: List<String> = emptyList(),
    val mtu: Int = 1500,
    /** Linux packet mark; Windows plans must pass null because its route table has no fwmark. */
    val fwmark: Int? = 438,
    val tunnelRoutes: List<String>,
    /** Explicit remote engine endpoint prefixes which must keep using the pre-tunnel route. */
    val bypassRoutes: List<String>,
    /** Routes public unicast networks through VPN while local/special networks use the host route. */
    val bypassLan: Boolean = false,
    val version: Int = CURRENT_VERSION,
    /** True for an external TUN provisioned and owned by the Linux network helper. */
    val externalTunnel: Boolean = false,
    /** DNS servers configured on the tunnel link by the platform route provider. */
    val dnsServers: List<String> = emptyList(),
    val egressOnly: Boolean = false,
    /** Exact egress-only engine interfaces accepted by the Windows packet kill-switch. */
    val permittedEgressInterfaces: List<String> = emptyList(),
    /** Bridge tables whose lifecycle is covered by this helper route lease on Linux. */
    val bridgeRouteTables: List<Int> = emptyList(),
    /** Exact Telegram and pinned DoH /32 routes owned by a protected Windows WARP lease. */
    val warpTelegramRoutes: List<WarpTelegramRoute> = emptyList(),
    /** Explicit user consent to temporarily hand over an identified managed VPN on Linux. */
    val consentHandover: Boolean = false,
    /** One prompt-bound Linux owner; helper handover fails closed without this identity. */
    val handoverIdentity: LinuxRouteHandoverIdentity? = null,
    /** Explicit group of Linux-only native egress leases for one policy connection. */
    val policyGroupId: String? = null,
) {
    init {
        require(version == CURRENT_VERSION) { "Unsupported route plan version $version" }
        require(interfaceName.isNotBlank() && interfaceName == interfaceName.trim() && '\u0000' !in interfaceName) {
            "Interface name must be a non-empty literal"
        }
        require(
            !externalTunnel ||
                interfaceName == "ozero-fptn" ||
                interfaceName == "ozero-urnet" ||
                interfaceName == SINGBOX_LINUX_INTERFACE
        ) {
            "External tunnel routes require a helper-owned Ozero interface"
        }
        require(mtu in MIN_MTU..MAX_MTU) { "MTU must be between $MIN_MTU and $MAX_MTU" }
        require(fwmark == null || fwmark > 0) { "fwmark must be a positive signed 32-bit integer" }
        require(
            bridgeRouteTables.size <= SINGBOX_BRIDGE_TABLE_INDEX_COUNT &&
                bridgeRouteTables == bridgeRouteTables.indices.map { SINGBOX_BRIDGE_TABLE_INDEX_BASE + it }
        ) { "Bridge route tables must use the reserved sing-box table range." }
        require(
            bridgeRouteTables.isEmpty() ||
                (
                    externalTunnel && interfaceName == SINGBOX_LINUX_INTERFACE && !egressOnly
                    )
        ) { "Bridge route tables require a full sing-box TUN route lease." }
        require(
            policyGroupId == null ||
                (
                    egressOnly &&
                        fwmark == MARKED_PROXY_FWMARK &&
                        java.util.UUID.fromString(policyGroupId).toString() == policyGroupId
                    )
        ) {
            "A policy group requires a canonical Linux egress lease identifier."
        }
        require(addresses.size <= MAX_PLAN_ENTRIES) { "Too many tunnel addresses" }
        require(tunnelRoutes.size in (if (egressOnly) 0..MAX_PLAN_ENTRIES else 1..MAX_PLAN_ENTRIES)) {
            "Tunnel route count is outside the supported limit"
        }
        require(!egressOnly || (!bypassLan && dnsServers.isEmpty() && tunnelRoutes.isEmpty())) {
            "Egress-only route plans cannot own system tunnel routes, LAN policy, or DNS"
        }
        require(!egressOnly || bypassRoutes.isNotEmpty()) {
            "Egress-only route plans require explicit upstream endpoint bypasses"
        }
        // Marked CIADPI sockets use a main-table fwmark rule, so there is no fixed upstream host route.
        val minimumBypassRoutes = if (fwmark == MARKED_PROXY_FWMARK) 0 else 1
        require(bypassRoutes.size in minimumBypassRoutes..MAX_PLAN_ENTRIES) {
            "Bypass route count is outside the supported limit"
        }
        require(dnsServers.size <= MAX_DNS_SERVERS) { "Too many tunnel DNS servers" }
        require(
            permittedEgressInterfaces.size <= 16 &&
                permittedEgressInterfaces.distinct().size == permittedEgressInterfaces.size
        ) {
            "Permitted egress interface list is invalid"
        }
        permittedEgressInterfaces.forEach { name ->
            require(name.matches(Regex("(?i)ozero[A-Za-z0-9_.-]{0,10}"))) {
                "Permitted egress interfaces must use reserved Ozero names"
            }
        }
        require(
            warpTelegramRoutes.size <= 64 &&
                warpTelegramRoutes.map(WarpTelegramRoute::destinationPrefix).distinct().size ==
                warpTelegramRoutes.size &&
                warpTelegramRoutes.map(WarpTelegramRoute::interfaceName).distinct().size <= 1
        ) {
            "WARP scoped route list is invalid"
        }
        warpTelegramRoutes.forEach { route ->
            require(route.interfaceName.matches(Regex("(?i)ozero[A-Za-z0-9_.-]{0,9}"))) {
                "WARP scoped routes require a reserved Ozero adapter"
            }
            val network = RouteInputs.network(route.destinationPrefix)
            require(
                network.prefix == route.destinationPrefix &&
                    network.address.family == 4 &&
                    network.prefix.substringAfterLast('/').toInt() == 32 &&
                    isScopedWarpTargetAddress(network.address.literal, 443)
            ) { "WARP scoped endpoint route must be an allowlisted IPv4 /32" }
        }
        require(dnsServers.isEmpty() || externalTunnel || interfaceName == FPTN_WINDOWS_INTERFACE) {
            "Tunnel DNS configuration is reserved for the external FPTN interface"
        }
        dnsServers.forEach(RouteInputs::ip)
        addresses.forEach(RouteInputs::addressPrefix)
        tunnelRoutes.forEach(RouteInputs::network)
        bypassRoutes.forEach { route ->
            val bypass = RouteInputs.network(route)
            require(bypass.prefix.substringAfterLast('/').toInt() == bypass.address.prefixBits) {
                "Upstream bypass routes must be exact endpoint host routes (/32 or /128)"
            }
        }
        if (bypassLan) {
            val publicRoutes = DesktopLanRoutePolicy.tunnelRoutes(tunnelRoutes.contains("2000::/3"))
            require(tunnelRoutes.size == publicRoutes.size && tunnelRoutes.toSet() == publicRoutes.toSet()) {
                "LAN-bypass route plans must use the validated public-route set"
            }
        }
    }

    companion object {
        const val CURRENT_VERSION = 1
        const val MAX_PLAN_ENTRIES = 256
        const val MAX_DNS_SERVERS = PortableNetwork.MAX_DNS_SERVERS
        const val MARKED_PROXY_FWMARK = 438
        const val FPTN_WINDOWS_INTERFACE = "ozero-fptn"
        const val SINGBOX_LINUX_INTERFACE = "ozero-sbox"
        const val SINGBOX_BRIDGE_TABLE_INDEX_BASE = 20_300
        const val SINGBOX_BRIDGE_TABLE_INDEX_COUNT = 3
        const val SINGBOX_WINDOWS_INTERFACE = "ozero-sbox"

        // sing-box system/mixed stacks need a second address inside the first prefix.
        val SINGBOX_TUN_ADDRESSES = listOf("10.89.0.1/30", "fd89::1/126")

        // Equal to the smallest Bridge target MTU (WARP 1280). Larger packets get ICMP
        // "fragmentation needed" from a local address, which Linux drops, so TLS stalls.
        const val SINGBOX_TUN_MTU = 1280
        const val MIN_MTU = 576
        const val MAX_MTU = 9000
    }
}

data class LinuxRouteHandoverIdentity(
    val interfaceName: String,
    val interfaceIndex: Int,
    val manager: String,
) {
    init {
        require(interfaceName.matches(Regex("[A-Za-z0-9_.-]{1,15}")))
        require(interfaceIndex > 0)
        require(manager in SUPPORTED_MANAGERS)
    }

    companion object {
        val SUPPORTED_MANAGERS = setOf(
            "network-manager", "systemd-openvpn", "systemd-wg-quick", "systemd-awg-quick",
        )
    }
}

data class WarpTelegramRoute(
    val interfaceName: String,
    val destinationPrefix: String,
)

/** Creates a native OS route lease. close() restores only state owned by that lease. */
interface RouteConfigurator {
    fun activate(plan: RoutePlan): AutoCloseable
}

class PlatformRouteConfigurator : RouteConfigurator {
    override fun activate(plan: RoutePlan): AutoCloseable = when {
        System.getProperty("os.name").startsWith("Linux", ignoreCase = true) ->
            LinuxRouteConfigurator().activate(plan)
        System.getProperty("os.name").startsWith("Windows", ignoreCase = true) ->
            WindowsRouteConfigurator().activate(plan)
        else -> throw RouteConfigurationException("Routing is not supported on this operating system")
    }
}

class RouteConfigurationException(
    message: String,
    cause: Throwable? = null,
    val pendingCleanup: AutoCloseable? = null,
    val helperDidNotRun: Boolean = false,
) : IllegalStateException(message, cause)

internal typealias IpAddress = ru.ozero.shared.routing.IpAddress
internal typealias IpNetwork = ru.ozero.shared.routing.IpNetwork

internal object RouteInputs {
    fun addressPrefix(value: String): IpNetwork = ru.ozero.shared.routing.RoutingAddresses.addressPrefix(value)
    fun network(value: String): IpNetwork = ru.ozero.shared.routing.RoutingAddresses.network(value)
    fun ip(value: String): IpAddress = ru.ozero.shared.routing.RoutingAddresses.ip(value)
}
