package ru.ozero.desktop.vpn.windows

import java.net.InetAddress
import java.time.Duration
import org.json.JSONArray
import ru.ozero.desktop.DesktopVpnRouteOwner
import ru.ozero.desktop.vpn.routing.RouteInputs
import ru.ozero.desktop.vpn.routing.WindowsRouteConfigurator

/** Read-only evidence of a routed tunnel. A driver description does not establish its application owner. */
internal object WindowsExternalVpnPreflight {
    internal val script = """
        ${'$'}ErrorActionPreference = 'Stop'
        [Console]::OutputEncoding = [System.Text.UTF8Encoding]::new()
        function Test-RoutedPrefix(${'$'}prefix, ${'$'}family) {
            ${'$'}parts = ${'$'}prefix -split '/', 2
            ${'$'}length = 0
            ${'$'}address = ${'$'}null
            if (${'$'}parts.Count -ne 2 -or ![int]::TryParse(${'$'}parts[1], [ref]${'$'}length) -or
                ![Net.IPAddress]::TryParse(${'$'}parts[0], [ref]${'$'}address)) { throw 'Invalid route prefix' }
            ${'$'}bytes = ${'$'}address.GetAddressBytes()
            ${'$'}v4 = ${'$'}bytes.Length -eq 4
            if ((${'$'}v4 -and ${'$'}family -notin @('IPv4', '2')) -or
                (!${'$'}v4 -and (${'$'}bytes.Length -ne 16 -or ${'$'}family -notin @('IPv6', '23')))) {
                throw 'Invalid route family'
            }
            if (${'$'}length -lt 0 -or ${'$'}length -gt (${'$'}bytes.Length * 8)) { throw 'Invalid prefix length' }
            if (${'$'}v4) {
                if (${'$'}length -ge 8 -and ${'$'}bytes[0] -eq 127) { return ${'$'}false }
                if (${'$'}length -ge 16 -and ${'$'}bytes[0] -eq 169 -and ${'$'}bytes[1] -eq 254) { return ${'$'}false }
                # Tailscale assigns 100.64.0.0/10 to tailnet nodes; it is not an exit route.
                if (${'$'}length -ge 10 -and ${'$'}bytes[0] -eq 100 -and (${'$'}bytes[1] -band 192) -eq 64) {
                    return ${'$'}false
                }
                if (${'$'}length -ge 4 -and ${'$'}bytes[0] -ge 224 -and ${'$'}bytes[0] -le 239) { return ${'$'}false }
            } else {
                if (${'$'}length -ge 10 -and ${'$'}bytes[0] -eq 254 -and (${'$'}bytes[1] -band 192) -eq 128) {
                    return ${'$'}false
                }
                if (${'$'}length -ge 8 -and ${'$'}bytes[0] -eq 255) { return ${'$'}false }
                # Tailscale's fixed ULA is a local tailnet prefix, not an Internet route.
                if (${'$'}length -ge 48 -and ${'$'}bytes[0] -eq 253 -and ${'$'}bytes[1] -eq 122 -and
                    ${'$'}bytes[2] -eq 17 -and ${'$'}bytes[3] -eq 92 -and ${'$'}bytes[4] -eq 161 -and ${'$'}bytes[5] -eq 224) {
                    return ${'$'}false
                }
                if (${'$'}length -eq 128 -and ${'$'}address.Equals([Net.IPAddress]::IPv6Loopback)) {
                    return ${'$'}false
                }
            }
            if (${'$'}length -eq (${'$'}bytes.Length * 8) -and
                (${'$'}address.Equals([Net.IPAddress]::Any) -or ${'$'}address.Equals([Net.IPAddress]::IPv6Any))) {
                return ${'$'}false
            }
            return ${'$'}true
        }
        ${'$'}adapters = @(Get-NetAdapter -IncludeHidden -ErrorAction Stop | Where-Object {
            ${'$'}_.Status -eq 'Up' -and
                ((${'$'}_.HardwareInterface -ne ${'$'}true -and ${'$'}_.InterfaceType -in @(23, 131)) -or
                ${'$'}_.InterfaceDescription -match
                    'WireGuard|Wintun|TAP-Windows|OpenVPN|Tailscale|Mullvad|Amnezia|Karing|Cloudflare|\bWARP\b')
        })
        ${'$'}ras = @()
        if (@(${'$'}adapters | Where-Object InterfaceType -eq 23).Count -gt 0) {
            if (-not (Get-Command Get-VpnConnection -Module VpnClient -ErrorAction SilentlyContinue)) {
                throw 'Windows VPN profile inspection is unavailable'
            }
            ${'$'}profiles = @(Get-VpnConnection -ErrorAction Stop) +
                @(Get-VpnConnection -AllUserConnection -ErrorAction Stop)
            ${'$'}ras = @(${'$'}profiles | Where-Object {
                ${'$'}_.ConnectionStatus -eq 'Connected' -and -not ${'$'}_.SplitTunneling
            })
        }
        ${'$'}allRoutes = @(Get-NetRoute -PolicyStore ActiveStore -ErrorAction Stop)
        ${'$'}nativeNames = @()
        if (${'$'}ras.Count -gt 0) {
            ${'$'}interfaces = @(Get-NetIPInterface -PolicyStore ActiveStore -ErrorAction Stop)
            ${'$'}native = @()
            foreach (${'$'}family in @('IPv4', 'IPv6')) {
                ${'$'}number = if (${'$'}family -eq 'IPv4') { '2' } else { '23' }
                ${'$'}prefix = if (${'$'}family -eq 'IPv4') { '0.0.0.0/0' } else { '::/0' }
                ${'$'}ranked = @(foreach (${'$'}route in ${'$'}allRoutes) {
                    if ([string]${'$'}route.AddressFamily -notin @(${'$'}family, ${'$'}number) -or
                        ${'$'}route.DestinationPrefix -ne ${'$'}prefix) { continue }
                    ${'$'}ip = @(${'$'}interfaces | Where-Object {
                        ${'$'}_.InterfaceIndex -eq ${'$'}route.InterfaceIndex -and
                            [string]${'$'}_.AddressFamily -in @(${'$'}family, ${'$'}number)
                    })
                    if (${'$'}ip.Count -eq 1) {
                        [pscustomobject]@{
                            Index = ${'$'}route.InterfaceIndex
                            Metric = [long]${'$'}route.RouteMetric + [long]${'$'}ip[0].InterfaceMetric
                        }
                    }
                })
                ${'$'}ranked = @(${'$'}ranked | Sort-Object Metric)
                if (${'$'}ranked.Count -eq 0) { continue }
                ${'$'}best = @(${'$'}ranked | Where-Object Metric -eq ${'$'}ranked[0].Metric |
                    Select-Object -ExpandProperty Index -Unique)
                if (${'$'}best.Count -ne 1) { continue }
                ${'$'}selected = @(${'$'}interfaces | Where-Object {
                    ${'$'}_.InterfaceIndex -eq ${'$'}best[0] -and
                        [string]${'$'}_.AddressFamily -in @(${'$'}family, ${'$'}number)
                })
                if (${'$'}selected.Count -ne 1) { continue }
                ${'$'}matches = @(${'$'}ras | Where-Object Name -eq ${'$'}selected[0].InterfaceAlias)
                if (${'$'}matches.Count -eq 1) { ${'$'}native += ${'$'}matches[0] }
            }
            ${'$'}unique = @(${'$'}native | Sort-Object Guid -Unique)
            if (${'$'}unique.Count -eq 1 -and
                @(${'$'}profiles | Where-Object Name -eq ${'$'}unique[0].Name).Count -eq 1) {
                ${'$'}nativeNames = @(${'$'}unique[0].Name)
            }
        }
        ${'$'}candidates = @{}
        foreach (${'$'}adapter in ${'$'}adapters) {
            ${'$'}index = [int]${'$'}adapter.ifIndex
            if (${'$'}index -le 0 -or ${'$'}candidates.ContainsKey(${'$'}index)) { throw 'Ambiguous adapter snapshot' }
            # Native RAS is handled by the existing profile-verified handover path.
            ${'$'}isRas = ${'$'}adapter.InterfaceType -eq 23 -and ${'$'}adapter.Name -in ${'$'}nativeNames
            if (!${'$'}isRas) { ${'$'}candidates[${'$'}index] = ${'$'}adapter }
        }
        ${'$'}rows = @{}
        ${'$'}allRoutes | ForEach-Object {
            ${'$'}index = [int]${'$'}_.InterfaceIndex
            if (${'$'}candidates.ContainsKey(${'$'}index) -and !${'$'}rows.ContainsKey(${'$'}index) -and
                [string]${'$'}_.Protocol -notin @('Local', '2') -and
                (Test-RoutedPrefix ([string]${'$'}_.DestinationPrefix) ([string]${'$'}_.AddressFamily))) {
                ${'$'}rows[${'$'}index] = @{
                    index = ${'$'}index
                    name = [string]${'$'}candidates[${'$'}index].Name
                    description = [string]${'$'}candidates[${'$'}index].InterfaceDescription
                    prefix = [string]${'$'}_.DestinationPrefix
                    family = [string]${'$'}_.AddressFamily
                }
            }
        }
        ConvertTo-Json -InputObject @(${'$'}rows.Values) -Compress -Depth 4
    """.trimIndent()

    fun snapshot(): Set<DesktopVpnRouteOwner> = parse(
        WindowsRouteConfigurator.PowerShellRunner().run(script, emptyMap(), timeout = Duration.ofSeconds(8)),
    )

    internal fun parse(output: String): Set<DesktopVpnRouteOwner> {
        val rows = JSONArray(output)
        require(rows.length() <= MAX_ROWS) { "Windows route snapshot is too large" }
        val interfaces = mutableMapOf<Int, DesktopVpnRouteOwner>()
        for (i in 0 until rows.length()) {
            val row = rows.getJSONObject(i)
            val name = row.getString("name").checkedLabel()
            val description = row.getString("description").checkedLabel()
            val index = row.getInt("index").also { require(it > 0) }
            val family = when (row.getString("family")) {
                "IPv4", "2" -> 4
                "IPv6", "23" -> 6
                else -> error("Unknown Windows route family")
            }
            val prefix = row.getString("prefix")
            val network = RouteInputs.network(prefix)
            require(network.address.family == family)
            if (!isRoutedPrefix(network.address.literal, prefix.substringAfterLast('/').toInt(), family)) continue
            val owner = DesktopVpnRouteOwner(name, description, index)
            val previous = interfaces.putIfAbsent(index, owner)
            require(previous == null || previous == owner) { "Ambiguous Windows adapter identity" }
        }
        return interfaces.values.toSet()
    }

    private fun isRoutedPrefix(literal: String, bits: Int, family: Int): Boolean {
        val address = InetAddress.getByName(literal)
        val bytes = address.address
        if (family == 4 && bytes.size == 4 && bits >= 10 && (bytes[0].toInt() and 0xFF) == 100 &&
            (bytes[1].toInt() and 0xFF) in 64..127
        ) return false
        if (family == 6 && bytes.size == 16 && bits >= 48 &&
            bytes.take(6).map { it.toInt() and 0xFF } == listOf(0xFD, 0x7A, 0x11, 0x5C, 0xA1, 0xE0)
        ) return false
        if (address.isLoopbackAddress && bits >= (if (family == 4) 8 else 128)) return false
        if (address.isLinkLocalAddress && bits >= (if (family == 4) 16 else 10)) return false
        if (address.isMulticastAddress && bits >= (if (family == 4) 4 else 8)) return false
        if (address.isAnyLocalAddress && bits == (if (family == 4) 32 else 128)) return false
        return true
    }

    private fun String.checkedLabel(): String {
        require(isNotBlank() && length <= MAX_LABEL && none { it.isISOControl() }) { "Invalid adapter identity" }
        return this
    }

    private const val MAX_ROWS = 16_384
    private const val MAX_LABEL = 512
}
