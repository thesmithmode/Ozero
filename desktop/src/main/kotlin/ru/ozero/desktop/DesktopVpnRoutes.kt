package ru.ozero.desktop

import java.math.BigInteger
import java.net.InetAddress
import java.nio.file.Files
import java.nio.file.Path
import org.json.JSONArray
import org.json.JSONObject
import ru.ozero.desktop.vpn.windows.BoundedProcessOutput

private val DESKTOP_LINUX_TUNNEL_KINDS = setOf(
    "tun",
    "wireguard",
    "amneziawg",
    "vti",
    "vti6",
    "xfrm",
    "ovpn",
)

internal data class DesktopVpnRouteOwner(
    val interfaceName: String,
    val displayName: String,
    val interfaceIndex: Int? = null,
    /** Set only by an explicit handover prompt retry; snapshots never populate this field. */
    val handoverManager: String? = null,
)

private fun desktopLinuxRouteCommand(arguments: List<String>): String = BoundedProcessOutput.run(
    { ProcessBuilder(desktopLinuxIpCommand(arguments)).redirectErrorStream(true).start() },
    8_000,
    2_000_000,
)

private fun desktopWindowsRouteCommand(arguments: List<String>): String = BoundedProcessOutput.run(
    { ProcessBuilder(arguments).redirectErrorStream(true).start() },
    8_000,
    2_000_000,
)

private fun desktopLinuxIpCommand(arguments: List<String>): List<String> {
    require(arguments.firstOrNull() == "ip") { "Unexpected Linux route command" }
    return listOf(DesktopVpnRoutes.linuxIpExecutable()) + arguments.drop(1)
}

internal object DesktopVpnRoutes {
    fun snapshot(): Set<DesktopVpnRouteOwner>? = snapshot(ignoreKnownInterfaces = true)

    fun preflightSnapshot(): Set<DesktopVpnRouteOwner>? = snapshot(ignoreKnownInterfaces = false)

    private fun snapshot(ignoreKnownInterfaces: Boolean): Set<DesktopVpnRouteOwner>? = runCatching {
        when {
            System.getProperty("os.name").startsWith("Linux", ignoreCase = true) -> linux(ignoreKnownInterfaces)
            System.getProperty("os.name").startsWith("Windows", ignoreCase = true) -> windows(ignoreKnownInterfaces)
            else -> null
        }
    }.getOrNull()

    internal fun linuxIpExecutable(isExecutable: (Path) -> Boolean = { Files.isExecutable(it) }): String =
        LINUX_IP_CANDIDATES.firstOrNull { isExecutable(Path.of(it)) } ?: LINUX_IP_CANDIDATES.first()

    internal class Ipv6RouteLookupUnavailable : IllegalStateException("IPv6 route lookup is unavailable")

    internal fun linux(
        ignoreKnownInterfaces: Boolean = true,
        runCommand: ((List<String>) -> String)? = null,
    ): Set<DesktopVpnRouteOwner> {
        val commandRunner = runCommand ?: ::desktopLinuxRouteCommand
        val lookupRunner = runCommand ?: ::linuxRouteLookup
        val links = JSONArray(commandRunner(listOf("ip", "-j", "-d", "link", "show")))
        val routes = JSONArray(commandRunner(listOf("ip", "-j", "-4", "route", "show", "table", "all")))
        val routes6 = JSONArray(commandRunner(listOf("ip", "-j", "-6", "route", "show", "table", "all")))
        val tunnels = linuxTunnels(links)
        val owners = mutableSetOf<DesktopVpnRouteOwner>()
        for ((family, array, destinations) in listOf(
            Triple("-4", routes, listOf("1.1.1.1", "149.112.112.112")),
            Triple("-6", routes6, listOf("2606:4700:4700::1111", "2620:fe::fe")),
        )) {
            val prefixes = tunnelPrefixes(array, tunnels)
            val candidates = prefixes.filter { (key, routesForFamily) ->
                (!ignoreKnownInterfaces || !isKnownOzeroInterface(key.first)) && coversDefault(routesForFamily, family)
            }.keys.map { it.first }.toSet()
            if (candidates.isEmpty()) continue
            val selected = selectedLinuxDevices(family, destinations, lookupRunner)
            owners += candidates.intersect(selected).map { tunnels.getValue(it) }

            owners += markedTunnelOwners(family, destinations, prefixes, tunnels, ignoreKnownInterfaces, lookupRunner)
        }
        return owners
    }

    private fun linuxTunnels(links: JSONArray): Map<String, DesktopVpnRouteOwner> = buildMap {
        for (index in 0 until links.length()) {
            val link = links.getJSONObject(index)
            val kind = link.optJSONObject("linkinfo")?.optString("info_kind").orEmpty()
            val flags = link.optJSONArray("flags")
            val up = flags != null && (0 until flags.length()).any { flags.optString(it) == "UP" }
            val name = link.optString("ifname")
            if (up && name.isNotBlank() && kind in DESKTOP_LINUX_TUNNEL_KINDS) {
                put(name, DesktopVpnRouteOwner(name, name, link.optInt("ifindex").takeIf { it > 0 }))
            }
        }
    }

    private fun tunnelPrefixes(
        array: JSONArray,
        tunnels: Map<String, DesktopVpnRouteOwner>,
    ): Map<Pair<String, String>, Set<String>> {
        val prefixes = mutableMapOf<Pair<String, String>, MutableSet<String>>()
        for (index in 0 until array.length()) {
            val route = array.getJSONObject(index)
            val name = route.optString("dev")
            if (name in tunnels) {
                val table = route.optString("table", "main")
                prefixes.getOrPut(name to table) { mutableSetOf() }.add(route.optString("dst"))
            }
        }
        return prefixes
    }

    private fun selectedLinuxDevices(
        family: String,
        destinations: List<String>,
        runCommand: (List<String>) -> String,
    ): Set<String> {
        val selected = destinations.flatMap { address ->
            // A failed lookup leaves ownership unknown. Never interpret it as a missing route.
            val lookup = try {
                JSONArray(runCommand(listOf("ip", "-j", family, "route", "get", address)))
            } catch (failure: Ipv6RouteLookupUnavailable) {
                if (family == "-6") return@flatMap emptyList()
                throw failure
            }
            val devices = (0 until lookup.length())
                .map { lookup.getJSONObject(it).getString("dev").also { name -> require(name.isNotBlank()) } }
            require(devices.isNotEmpty())
            devices
        }.toSet()
        return selected
    }

    private fun linuxRouteLookup(arguments: List<String>): String {
        val output = BoundedProcessOutput.run(
            {
                ProcessBuilder(desktopLinuxIpCommand(arguments)).redirectErrorStream(true).apply {
                    environment()["LC_ALL"] = "C"
                }.start()
            },
            timeoutMillis = 3_000,
            maximumOutputBytes = 8_192,
            failOnNonZeroExit = false,
            timeoutMessage = "Linux route lookup timed out",
        )
        if (output.trimStart().startsWith("[")) return output
        val unavailable = listOf("Network is unreachable", "Network is down", "Address family not supported")
        if ("-6" in arguments && unavailable.any(output::contains)) throw Ipv6RouteLookupUnavailable()
        throw IllegalStateException("Linux route lookup failed")
    }

    // A marked sing-tun route is a hint. The privileged helper verifies nftables and the TUN owner.
    private fun markedTunnelOwners(
        family: String,
        destinations: List<String>,
        prefixes: Map<Pair<String, String>, Set<String>>,
        tunnels: Map<String, DesktopVpnRouteOwner>,
        ignoreKnownInterfaces: Boolean,
        runCommand: (List<String>) -> String,
    ): Set<DesktopVpnRouteOwner> {
        val rules = JSONArray(runCommand(listOf("ip", "-j", family, "rule", "show")))
        val tables = redirectMarkTables(rules)
        val marked = prefixes.filter { (key, routesForFamily) ->
            (!ignoreKnownInterfaces || !isKnownOzeroInterface(key.first)) &&
                routingNumber(key.second) in tables &&
                coversDefault(routesForFamily, family)
        }.keys
        if (marked.isEmpty()) return emptySet()
        val devices = destinations.flatMap { address ->
            markedLinuxDevices(family, address, marked, runCommand)
        }.toSet()
        if (devices.isEmpty()) return emptySet()
        return devices.map { tunnels.getValue(it) }.toSet()
    }

    private fun markedLinuxDevices(
        family: String,
        address: String,
        marked: Set<Pair<String, String>>,
        runCommand: (List<String>) -> String,
    ): List<String> {
        val lookup = try {
            JSONArray(runCommand(listOf("ip", "-j", family, "route", "get", address, "mark", "0x2023")))
        } catch (failure: Ipv6RouteLookupUnavailable) {
            if (family == "-6") return emptyList()
            throw failure
        }
        require(lookup.length() > 0) { "Marked VPN route is unavailable" }
        return (0 until lookup.length()).map { index ->
            val row = lookup.getJSONObject(index)
            val device = row.getString("dev")
            val table = routingNumber(row.opt("table"))
            require(marked.any { it.first == device && routingNumber(it.second) == table }) {
                "Marked VPN route is ambiguous"
            }
            device
        }
    }

    private val windowsDefaultCoverage = """
        function Test-CompletePrefixes(${'$'}group, ${'$'}bits) {
            # Adjacent sibling CIDRs fold into their parent. Only the empty prefix covers a family.
            ${'$'}default = if (${'$'}bits -eq 32) { '0.0.0.0/0' } else { '::/0' }
            if (${'$'}group.DestinationPrefix -contains ${'$'}default) { return ${'$'}true }
            if (${'$'}group.Count -eq 1 -and !${'$'}group[0].DestinationPrefix.EndsWith('/0')) {
                return ${'$'}false
            }
            ${'$'}seen = [System.Collections.Generic.HashSet[string]]::new()
            foreach (${'$'}route in ${'$'}group) {
                ${'$'}parts = ${'$'}route.DestinationPrefix -split '/', 2
                ${'$'}length = 0
                ${'$'}ip = ${'$'}null
                if (${'$'}parts.Count -ne 2 -or ![int]::TryParse(${'$'}parts[1], [ref]${'$'}length) -or
                    ${'$'}length -lt 0 -or ${'$'}length -gt ${'$'}bits -or
                    ![System.Net.IPAddress]::TryParse(${'$'}parts[0], [ref]${'$'}ip)) { continue }
                ${'$'}bytes = ${'$'}ip.GetAddressBytes()
                if (${'$'}bytes.Length * 8 -ne ${'$'}bits) { continue }
                if (${'$'}length -eq 0) { return ${'$'}true }
                ${'$'}binary = -join @(${'$'}bytes | ForEach-Object { [Convert]::ToString(${'$'}_, 2).PadLeft(8, '0') })
                ${'$'}key = ${'$'}binary.Substring(0, ${'$'}length)
                while (${'$'}key.Length -gt 0) {
                    ${'$'}parent = ${'$'}key.Substring(0, ${'$'}key.Length - 1)
                    ${'$'}sibling = if (${'$'}key.EndsWith('0')) { ${'$'}parent + '1' } else { ${'$'}parent + '0' }
                    if (!${'$'}seen.Remove(${'$'}sibling)) { break }
                    ${'$'}key = ${'$'}parent
                }
                if (${'$'}key.Length -eq 0) { return ${'$'}true }
                [void]${'$'}seen.Add(${'$'}key)
            }
            return ${'$'}false
        }
    """.trimIndent()

    private fun windowsRouteArguments(): List<String> {
        val script = """
            [Console]::OutputEncoding = [System.Text.UTF8Encoding]::new()
            ${'$'}ErrorActionPreference = 'Stop'
            ${'$'}adapters = @{}
            Get-NetAdapter -IncludeHidden | Where-Object Status -eq 'Up' | ForEach-Object {
                if (${'$'}_.InterfaceType -in @(23, 131) -or
                    ${'$'}_.InterfaceDescription -match 'WireGuard|Wintun|TAP-Windows|OpenVPN|Tailscale|Mullvad|Amnezia|Karing') {
                    ${'$'}adapters[[int]${'$'}_.ifIndex] = @{ name = ${'$'}_.Name; description = ${'$'}_.InterfaceDescription }
                }
            }
            ${'$'}routes = @(Get-NetRoute -PolicyStore ActiveStore | ForEach-Object {
                ${'$'}route = ${'$'}_
                ${'$'}family = switch ([string]${'$'}route.AddressFamily) {
                    '2' { 'IPv4' }
                    'IPv4' { 'IPv4' }
                    '23' { 'IPv6' }
                    'IPv6' { 'IPv6' }
                    default { throw 'Unknown route address family' }
                }
                [pscustomobject]@{
                    InterfaceIndex = ${'$'}route.InterfaceIndex
                    DestinationPrefix = ${'$'}route.DestinationPrefix
                    Family = ${'$'}family
                }
            })
            ${'$'}selected = @{ IPv4 = @(); IPv6 = @() }
            foreach (${'$'}family in @('IPv4', 'IPv6')) {
                ${'$'}possible = @(${'$'}routes | Where-Object {
                    ${'$'}adapters.ContainsKey([int]${'$'}_.InterfaceIndex) -and
                    ${'$'}_.Family -eq ${'$'}family
                })
                ${'$'}bits = if (${'$'}family -eq 'IPv4') { 32 } else { 128 }
                ${'$'}coversFamily = ${'$'}false
                foreach (${'$'}candidate in (${'$'}possible | Group-Object InterfaceIndex)) {
                    if (Test-CompletePrefixes ${'$'}candidate.Group ${'$'}bits) {
                        ${'$'}coversFamily = ${'$'}true
                        break
                    }
                }
                if (!${'$'}coversFamily) { continue }
                ${'$'}addresses = if (${'$'}family -eq 'IPv4') {
                    @('1.1.1.1', '149.112.112.112')
                } else {
                    @('2606:4700:4700::1111', '2620:fe::fe')
                }
                ${'$'}indices = @()
                foreach (${'$'}address in ${'$'}addresses) {
                    ${'$'}found = @(Find-NetRoute -RemoteIPAddress ${'$'}address -ErrorAction Stop | Where-Object { ${'$'}_.DestinationPrefix })
                    if (${'$'}found.Count -eq 0) { throw 'Route lookup returned no route' }
                    ${'$'}indices += ${'$'}found.InterfaceIndex
                }
                ${'$'}unique = @(${'$'}indices | Select-Object -Unique)
                if (${'$'}unique.Count -ne 1) { throw 'VPN route selection is ambiguous' }
                ${'$'}selected[${'$'}family] = ${'$'}unique
            }
            ${'$'}rows = @(${'$'}routes | ForEach-Object {
                if (${'$'}_.InterfaceIndex -in ${'$'}selected[${'$'}_.Family] -and
                    ${'$'}adapters.ContainsKey([int]${'$'}_.InterfaceIndex)) {
                    @{
                        name = ${'$'}adapters[[int]${'$'}_.InterfaceIndex].name
                        description = ${'$'}adapters[[int]${'$'}_.InterfaceIndex].description
                        index = [int]${'$'}_.InterfaceIndex
                        prefix = ${'$'}_.DestinationPrefix
                        family = ${'$'}_.Family
                    }
                }
            })
            ConvertTo-Json -InputObject ${'$'}rows -Compress -Depth 4
        """.trimIndent()
        return listOf(
            "powershell.exe", "-NoProfile", "-NonInteractive", "-Command", "$windowsDefaultCoverage\n$script",
        )
    }

    internal fun windows(
        ignoreKnownInterfaces: Boolean = true,
        runCommand: (List<String>) -> String = ::desktopWindowsRouteCommand,
    ): Set<DesktopVpnRouteOwner> {
        val rows = JSONArray(runCommand(windowsRouteArguments()))
        val prefixes = mutableMapOf<Pair<DesktopVpnRouteOwner, String>, MutableSet<String>>()
        for (index in 0 until rows.length()) {
            val row: JSONObject = rows.getJSONObject(index)
            val owner = DesktopVpnRouteOwner(
                row.getString("name"), row.getString("description"), row.optInt("index").takeIf { it > 0 },
            )
            if (ignoreKnownInterfaces && isKnownOzeroInterface(owner.interfaceName)) continue
            prefixes.getOrPut(owner to row.getString("family")) { mutableSetOf() }.add(row.getString("prefix"))
        }
        return prefixes.filter { (key, values) ->
            when (key.second) {
                "IPv4" -> coversDefault(values, "-4")
                "IPv6" -> coversDefault(values, "-6")
                else -> false
            }
        }.keys.map { it.first }.toSet()
    }

    internal fun coversDefault(prefixes: Set<String>): Boolean =
        coversDefault(prefixes, "-4") || coversDefault(prefixes, "-6")
}

private val LINUX_IP_CANDIDATES = listOf("/usr/sbin/ip", "/sbin/ip", "/bin/ip", "/usr/bin/ip")

private fun routingNumber(value: Any?): Long? = when (value) {
    is Int -> value.toLong().takeIf { it in 0..0xffffffffL }
    is Long -> value.takeIf { it in 0..0xffffffffL }
    is String -> when {
        value.matches(Regex("0x[0-9a-fA-F]{1,8}")) -> value.substring(2).toLongOrNull(16)
        value.matches(Regex("[0-9]{1,10}")) -> value.toLongOrNull()?.takeIf { it <= 0xffffffffL }
        else -> null
    }
    else -> null
}

private fun redirectMarkTables(rules: JSONArray): Set<Long> {
    val allowed = setOf("priority", "src", "dst", "fwmark", "fwmask", "table", "protocol")
    val tables = mutableSetOf<Long>()
    for (index in 0 until rules.length()) {
        val rule = rules.optJSONObject(index) ?: continue
        if (rule.keys().asSequence().any { it !in allowed }) continue
        if (rule.optString("src", "all") != "all" || rule.optString("dst", "all") != "all") continue
        if (routingNumber(rule.opt("fwmark")) != 0x2023L) continue
        if (routingNumber(if (rule.has("fwmask")) rule.opt("fwmask") else 0xffffffffL) != 0xffffffffL) continue
        val table = routingNumber(rule.opt("table")) ?: continue
        if (table !in setOf(0L, 253L, 254L, 255L)) tables += table
    }
    return tables
}

private fun coversDefault(prefixes: Set<String>, family: String): Boolean {
    val bits = when (family) {
        "-4" -> 32
        "-6" -> 128
        else -> return false
    }
    if ("default" in prefixes) return true
    val ranges = prefixes.mapNotNull { prefixRange(it, bits) }.sortedBy { it.first }
    var next = BigInteger.ZERO
    for ((start, end) in ranges) {
        if (start > next) return false
        if (end >= next) next = end + BigInteger.ONE
        if (next >= BigInteger.ONE.shiftLeft(bits)) return true
    }
    return false
}

private fun prefixRange(prefix: String, bits: Int): Pair<BigInteger, BigInteger>? {
    val parts = prefix.split('/')
    if (parts.size != 2) return null
    val length = parts[1].toIntOrNull()?.takeIf { it in 0..bits } ?: return null
    val address = parts[0]
    val bytes = if (bits == 32) {
        val octets = address.split('.')
        if (octets.size != 4 || octets.any { !it.matches(Regex("[0-9]{1,3}")) }) return null
        val values = octets.map { it.toIntOrNull()?.takeIf { octet -> octet in 0..255 } ?: return null }
        ByteArray(4) { values[it].toByte() }
    } else {
        if (!address.contains(':') || !address.matches(Regex("[0-9a-fA-F:.]+"))) return null
        runCatching { InetAddress.getByName(address).address }.getOrNull()?.takeIf { it.size == 16 }
            ?: return null
    }
    val hostBits = bits - length
    val start = BigInteger(1, bytes).shiftRight(hostBits).shiftLeft(hostBits)
    return start to start + BigInteger.ONE.shiftLeft(hostBits) - BigInteger.ONE
}

internal fun desktopTakeoverBaseline(routes: Set<DesktopVpnRouteOwner>?): Set<DesktopVpnRouteOwner> =
    routes.orEmpty().toSet()

private fun isKnownOzeroInterface(name: String): Boolean =
    name.lowercase() in setOf("ozero0", "ozero-fptn", "ozero-urnet", "ozero-sbox") ||
        name.matches(Regex("(?i)ozero[0-9a-f]{9}"))

internal fun desktopTakeoverBaselineAfterStart(
    routes: Set<DesktopVpnRouteOwner>,
    consentHandover: Boolean,
): Set<DesktopVpnRouteOwner> = if (consentHandover) emptySet() else routes

internal class DesktopVpnTakeoverDetector(initialBaseline: Set<DesktopVpnRouteOwner>? = null) {
    private var baseline: Set<DesktopVpnRouteOwner>? = initialBaseline
    private var previous: Set<DesktopVpnRouteOwner> = emptySet()
    private var missing: Set<DesktopVpnRouteOwner> = emptySet()

    val needsConfirmation: Boolean get() = previous.isNotEmpty() || missing.isNotEmpty()

    fun observe(snapshot: Set<DesktopVpnRouteOwner>?): DesktopVpnRouteOwner? {
        if (snapshot == null) {
            previous = emptySet()
            missing = emptySet()
            return null
        }
        val initial = baseline
        if (initial == null) {
            baseline = snapshot
            return null
        }
        val newOwners = snapshot - initial
        val confirmed = newOwners.intersect(previous).firstOrNull()
        previous = newOwners
        val absent = initial - snapshot
        baseline = initial - absent.intersect(missing)
        missing = absent.intersect(baseline.orEmpty())
        return confirmed
    }
}
