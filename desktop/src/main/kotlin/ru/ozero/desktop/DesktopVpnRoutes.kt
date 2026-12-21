package ru.ozero.desktop

import org.json.JSONArray
import org.json.JSONObject
import ru.ozero.desktop.vpn.windows.BoundedProcessOutput

internal data class DesktopVpnRouteOwner(val interfaceName: String, val displayName: String)

internal object DesktopVpnRoutes {
    fun snapshot(): Set<DesktopVpnRouteOwner>? = runCatching {
        when {
            System.getProperty("os.name").startsWith("Linux", ignoreCase = true) -> linux()
            System.getProperty("os.name").startsWith("Windows", ignoreCase = true) -> windows()
            else -> null
        }
    }.getOrNull()

    private fun command(arguments: List<String>): String = BoundedProcessOutput.run(
        { ProcessBuilder(arguments).redirectErrorStream(true).start() },
        8_000,
        2_000_000,
    )

    private fun linux(): Set<DesktopVpnRouteOwner> {
        val links = JSONArray(command(listOf("ip", "-j", "-d", "link", "show")))
        fun optionalRoutes(arguments: List<String>): JSONArray =
            runCatching { JSONArray(command(arguments)) }.getOrElse { JSONArray() }
        val routes = JSONArray(command(listOf("ip", "-j", "-4", "route", "show", "table", "all")))
        val routes6 = JSONArray(command(listOf("ip", "-j", "-6", "route", "show", "table", "all")))
        val tunnels = buildMap {
            for (index in 0 until links.length()) {
                val link = links.getJSONObject(index)
                val kind = link.optJSONObject("linkinfo")?.optString("info_kind").orEmpty()
                val flags = link.optJSONArray("flags")
                val up = flags != null && (0 until flags.length()).any { flags.optString(it) == "UP" }
                val name = link.optString("ifname")
                if (up && name.isNotBlank() && kind in setOf("tun", "wireguard", "vti", "vti6", "xfrm", "ovpn")) {
                    put(name, name)
                }
            }
        }
        val prefixes = mutableMapOf<String, MutableSet<String>>()
        for (array in listOf(routes, routes6)) {
            for (index in 0 until array.length()) {
                val route = array.getJSONObject(index)
                val name = route.optString("dev")
                if (name in tunnels) prefixes.getOrPut(name) { mutableSetOf() }.add(route.optString("dst"))
            }
        }
        val selected = listOf(
            listOf("-4", "1.1.1.1"), listOf("-4", "9.9.9.9"),
            listOf("-6", "2606:4700:4700::1111"), listOf("-6", "2620:fe::fe"),
        ).flatMap { (family, address) ->
            val lookup = optionalRoutes(listOf("ip", "-j", family, "route", "get", address))
            (0 until lookup.length()).mapNotNull { lookup.getJSONObject(it).optString("dev").ifBlank { null } }
        }.toSet()
        return prefixes.filterKeys { it in selected && !it.startsWith("ozero", ignoreCase = true) }
            .filterValues(::coversDefault).keys.map { DesktopVpnRouteOwner(it, tunnels.getValue(it)) }.toSet()
    }

    private fun windows(): Set<DesktopVpnRouteOwner> {
        val script = """
            [Console]::OutputEncoding = [System.Text.UTF8Encoding]::new()
            ${'$'}ErrorActionPreference = 'Stop'
            ${'$'}adapters = @{}
            Get-NetAdapter -IncludeHidden | Where-Object Status -eq 'Up' | ForEach-Object {
                if (${'$'}_.InterfaceType -in @(23, 131) -or ${'$'}_.InterfaceDescription -match 'WireGuard|Wintun|TAP-Windows|OpenVPN|Tailscale|Mullvad|Amnezia|Karing') {
                    ${'$'}adapters[[int]${'$'}_.ifIndex] = @{ name = ${'$'}_.Name; description = ${'$'}_.InterfaceDescription }
                }
            }
            ${'$'}selected = @('1.1.1.1', '9.9.9.9', '2606:4700:4700::1111', '2620:fe::fe') | ForEach-Object {
                try {
                    (Find-NetRoute -RemoteIPAddress ${'$'}_ -ErrorAction Stop | Where-Object { ${'$'}_.DestinationPrefix }).InterfaceIndex
                } catch { }
            }
            ${'$'}rows = @(Get-NetRoute -PolicyStore ActiveStore | ForEach-Object {
                if (${'$'}_.InterfaceIndex -in ${'$'}selected -and ${'$'}adapters.ContainsKey([int]${'$'}_.InterfaceIndex)) {
                    @{ name = ${'$'}adapters[[int]${'$'}_.InterfaceIndex].name; description = ${'$'}adapters[[int]${'$'}_.InterfaceIndex].description; prefix = ${'$'}_.DestinationPrefix }
                }
            })
            ConvertTo-Json -InputObject ${'$'}rows -Compress -Depth 4
        """.trimIndent()
        val rows = JSONArray(command(listOf("powershell.exe", "-NoProfile", "-NonInteractive", "-Command", script)))
        val prefixes = mutableMapOf<DesktopVpnRouteOwner, MutableSet<String>>()
        for (index in 0 until rows.length()) {
            val row: JSONObject = rows.getJSONObject(index)
            val owner = DesktopVpnRouteOwner(row.getString("name"), row.getString("description"))
            if (owner.interfaceName.startsWith("ozero", ignoreCase = true)) continue
            prefixes.getOrPut(owner) { mutableSetOf() }.add(row.getString("prefix"))
        }
        return prefixes.filterValues(::coversDefault).keys
    }

    internal fun coversDefault(prefixes: Set<String>): Boolean =
        "default" in prefixes || "0.0.0.0/0" in prefixes || "::/0" in prefixes ||
            ("0.0.0.0/1" in prefixes && "128.0.0.0/1" in prefixes) ||
            ("::/1" in prefixes && "8000::/1" in prefixes)
}

internal class DesktopVpnTakeoverDetector {
    private var baseline: Set<DesktopVpnRouteOwner>? = null
    private var previous: Set<DesktopVpnRouteOwner> = emptySet()

    val needsConfirmation: Boolean get() = previous.isNotEmpty()

    fun observe(snapshot: Set<DesktopVpnRouteOwner>?): DesktopVpnRouteOwner? {
        if (snapshot == null) {
            previous = emptySet()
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
        return confirmed
    }
}
