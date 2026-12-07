package ru.ozero.desktop.vpn.routing

import java.net.Inet6Address
import java.net.InetAddress
import ru.ozero.desktop.engines.tgwss.TelegramDestination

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
    /** Exact allowlisted Telegram /32 routes owned by a protected Windows WARP lease. */
    val warpTelegramRoutes: List<WarpTelegramRoute> = emptyList(),
    /** Explicit user consent to temporarily hand over an identified managed VPN on Linux. */
    val consentHandover: Boolean = false,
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
            bridgeRouteTables.size <= 1 &&
                bridgeRouteTables.distinct().size == bridgeRouteTables.size &&
                bridgeRouteTables.all { it == SINGBOX_BRIDGE_TABLE_INDEX_BASE }
        ) { "Bridge route tables must use the reserved sing-box table range." }
        require(
            bridgeRouteTables.isEmpty() ||
                (
                    externalTunnel && interfaceName == SINGBOX_LINUX_INTERFACE && !egressOnly
                    )
        ) { "Bridge route tables require a full sing-box TUN route lease." }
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
            "WARP Telegram route list is invalid"
        }
        warpTelegramRoutes.forEach { route ->
            require(route.interfaceName.matches(Regex("(?i)ozero[A-Za-z0-9_.-]{0,9}"))) {
                "WARP Telegram routes require a reserved Ozero adapter"
            }
            val network = RouteInputs.network(route.destinationPrefix)
            require(
                network.prefix == route.destinationPrefix &&
                    network.address.family == 4 &&
                    network.prefix.substringAfterLast('/').toInt() == 32 &&
                    TelegramDestination.resolve(network.address.literal, 443) != null
            ) { "WARP Telegram route must be an allowlisted IPv4 /32" }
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
        const val MAX_DNS_SERVERS = 8
        const val MARKED_PROXY_FWMARK = 438
        const val FPTN_WINDOWS_INTERFACE = "ozero-fptn"
        const val SINGBOX_LINUX_INTERFACE = "ozero-sbox"
        const val SINGBOX_BRIDGE_TABLE_INDEX_BASE = 20_300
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

internal data class IpAddress(val literal: String, val family: Int, val prefixBits: Int)
internal data class IpNetwork(val prefix: String, val address: IpAddress)

internal object RouteInputs {
    fun addressPrefix(value: String): IpNetwork {
        require(value.isNotBlank() && value == value.trim() && '\u0000' !in value) {
            "Interface address must be numeric CIDR"
        }
        val parts = value.split('/')
        require(parts.size == 2) { "Interface address must be in CIDR notation" }
        val address = ip(parts[0])
        val bits = parts[1].toIntOrNull()
        require(bits != null && bits in 0..address.prefixBits) { "Interface address prefix length is invalid" }
        return IpNetwork("${address.literal}/$bits", address)
    }

    fun network(value: String): IpNetwork {
        require(value.isNotBlank() && value == value.trim() && '\u0000' !in value) {
            "Route must be a numeric CIDR prefix"
        }
        val parts = value.split('/')
        require(parts.size == 2) { "Route must be in CIDR notation" }
        val address = ip(parts[0])
        val prefix = parts[1].toIntOrNull()
        require(prefix != null && prefix in 0..address.prefixBits) { "Route prefix length is invalid" }
        val bytes = InetAddress.getByName(address.literal).address
        var remaining = prefix
        for (index in bytes.indices) {
            val retainedBits = remaining.coerceIn(0, Byte.SIZE_BITS)
            val mask = if (retainedBits == 0) 0 else (0xFF shl (Byte.SIZE_BITS - retainedBits)) and 0xFF
            bytes[index] = (bytes[index].toInt() and mask).toByte()
            remaining -= retainedBits
        }
        val networkAddress = canonicalAddress(bytes)
        return IpNetwork("$networkAddress/$prefix", address)
    }

    fun ip(value: String): IpAddress {
        require(value.isNotBlank() && value == value.trim() && '\u0000' !in value && '%' !in value) {
            "IP address must be a numeric literal without whitespace or zone identifiers"
        }
        val bytes: ByteArray = if (value.contains(':')) {
            val parsed = try {
                InetAddress.getByName(value)
            } catch (failure: Exception) {
                throw IllegalArgumentException("Invalid IPv6 address", failure)
            }
            require(parsed is Inet6Address) { "Expected a numeric IPv6 address" }
            parsed.address
        } else {
            val octets = value.split('.')
            require(octets.size == 4) { "Expected a numeric IPv4 or IPv6 address" }
            ByteArray(4) { index ->
                val octet = octets[index]
                require(octet.isNotEmpty() && octet.all { it in '0'..'9' }) { "Invalid IPv4 octet" }
                require(octet == "0" || !octet.startsWith('0')) { "IPv4 octets cannot have leading zeroes" }
                val number = octet.toIntOrNull()
                require(number != null && number in 0..255) { "IPv4 octet is outside 0..255" }
                number.toByte()
            }
        }
        val literal = canonicalAddress(bytes)
        return IpAddress(literal, if (bytes.size == 4) 4 else 6, bytes.size * Byte.SIZE_BITS)
    }

    private fun canonicalAddress(bytes: ByteArray): String {
        if (bytes.size == 4) return InetAddress.getByAddress(bytes).hostAddress
        val words = (0 until 8).map { index ->
            ((bytes[index * 2].toInt() and 0xff) shl 8) or (bytes[index * 2 + 1].toInt() and 0xff)
        }
        var bestStart = -1
        var bestLength = 0
        var index = 0
        while (index < words.size) {
            if (words[index] != 0) {
                index++
                continue
            }
            val start = index
            while (index < words.size && words[index] == 0) index++
            val length = index - start
            if (length >= 2 && length > bestLength) {
                bestStart = start
                bestLength = length
            }
        }
        if (bestStart < 0) return words.joinToString(":") { it.toString(16) }
        val left = words.take(bestStart).joinToString(":") { it.toString(16) }
        val right = words.drop(bestStart + bestLength).joinToString(":") { it.toString(16) }
        return "$left::$right"
    }
}
