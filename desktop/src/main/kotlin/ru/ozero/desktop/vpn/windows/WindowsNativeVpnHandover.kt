package ru.ozero.desktop.vpn.windows

import java.time.Duration
import java.util.Base64
import ru.ozero.desktop.vpn.routing.RouteConfigurationException
import ru.ozero.desktop.vpn.routing.WindowsRouteConfigurator

internal object WindowsNativeVpnHandover {
    private val discover = """
        ${'$'}ErrorActionPreference = 'Stop'
        ${'$'}unique = @()
        if (-not (Get-Command Get-VpnConnection -Module VpnClient -ErrorAction SilentlyContinue)) {
            throw 'Native VPN discovery is unavailable'
        }
        ${'$'}profiles = @(Get-VpnConnection) + @(Get-VpnConnection -AllUserConnection)
        ${'$'}connected = @(${'$'}profiles | Where-Object { ${'$'}_.ConnectionStatus -eq 'Connected' -and -not ${'$'}_.SplitTunneling })
        ${'$'}candidates = @()
        ${'$'}families = if (${'$'}connected.Count -gt 0) { @('IPv4', 'IPv6') } else { @() }
        ${'$'}allRoutes = @()
        ${'$'}allInterfaces = @()
        if (${'$'}connected.Count -gt 0) {
            try {
                ${'$'}allRoutes = @(Get-NetRoute -PolicyStore ActiveStore -ErrorAction Stop)
                ${'$'}allInterfaces = @(Get-NetIPInterface -PolicyStore ActiveStore -ErrorAction Stop)
            } catch {
                throw 'Native VPN route inspection failed'
            }
        }
        foreach (${'$'}family in ${'$'}families) {
            ${'$'}prefix = if (${'$'}family -eq 'IPv4') { '0.0.0.0/0' } else { '::/0' }
            ${'$'}familyNumber = if (${'$'}family -eq 'IPv4') { '2' } else { '23' }
            ${'$'}interfaces = @(${'$'}allInterfaces | Where-Object {
                [string]${'$'}_.AddressFamily -in @(${'$'}family, ${'$'}familyNumber)
            })
            ${'$'}routes = @(${'$'}allRoutes | Where-Object {
                [string]${'$'}_.AddressFamily -in @(${'$'}family, ${'$'}familyNumber) -and ${'$'}_.DestinationPrefix -eq ${'$'}prefix
            })
            ${'$'}ranked = @(foreach (${'$'}route in ${'$'}routes) {
                ${'$'}ip = @(${'$'}interfaces | Where-Object InterfaceIndex -eq ${'$'}route.InterfaceIndex)
                if (${'$'}ip.Count -eq 1) {
                    [pscustomobject]@{ Index = ${'$'}route.InterfaceIndex; Metric = [long]${'$'}route.RouteMetric + [long]${'$'}ip[0].InterfaceMetric }
                }
            })
            ${'$'}ranked = @(${'$'}ranked | Sort-Object Metric)
            if (${'$'}ranked.Count -eq 0) { continue }
            ${'$'}best = @(${'$'}ranked | Where-Object Metric -eq ${'$'}ranked[0].Metric | Select-Object -ExpandProperty Index -Unique)
            if (${'$'}best.Count -ne 1) { continue }
            ${'$'}selected = @(${'$'}interfaces | Where-Object InterfaceIndex -eq ${'$'}best[0])
            if (${'$'}selected.Count -ne 1) { continue }
            ${'$'}matches = @(${'$'}profiles | Where-Object {
                ${'$'}_.ConnectionStatus -eq 'Connected' -and -not ${'$'}_.SplitTunneling -and
                    ${'$'}_.Name -eq ${'$'}selected[0].InterfaceAlias
            })
            if (${'$'}matches.Count -eq 1) { ${'$'}candidates += ${'$'}matches[0] }
        }
        ${'$'}unique = @(${'$'}candidates | Sort-Object Guid -Unique)
        if (${'$'}unique.Count -gt 1) { throw 'Multiple native VPN default routes' }
        if (${'$'}unique.Count -eq 1) {
            ${'$'}profile = ${'$'}unique[0]
            if (@(${'$'}profiles | Where-Object Name -eq ${'$'}profile.Name).Count -ne 1) { throw 'Ambiguous VPN profile' }
            ${'$'}encoded = [Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes(${'$'}profile.Name))
            Write-Output ('VPN|' + ${'$'}encoded + '|' + [string]${'$'}profile.RememberCredential + '|' + [string]${'$'}profile.Guid)
        }
    """.trimIndent()

    internal val disconnectScript = ". {\n" + discover + "\n}\n" + """
            if (${'$'}unique.Count -ne 1 -or ${'$'}unique[0].Name -ne ${'$'}env:OZERO_VPN_NAME -or
                [guid]${'$'}unique[0].Guid -ne [guid]${'$'}env:OZERO_VPN_GUID) { throw 'Native VPN changed' }
            ${'$'}folder = if (${'$'}unique[0].AllUserConnection) { 'CommonApplicationData' } else { 'ApplicationData' }
            ${'$'}book = Join-Path ([Environment]::GetFolderPath(${'$'}folder)) 'Microsoft\Network\Connections\Pbk\rasphone.pbk'
            & (Join-Path ${'$'}env:SystemRoot 'System32\rasdial.exe') ${'$'}env:OZERO_VPN_NAME "/phonebook:${'$'}book" /disconnect *> ${'$'}null
            if (${'$'}LASTEXITCODE -ne 0) { throw 'Native VPN disconnect failed' }
            ${'$'}deadline = [Diagnostics.Stopwatch]::StartNew()
            do {
                ${'$'}profiles = @(Get-VpnConnection) + @(Get-VpnConnection -AllUserConnection)
                ${'$'}matches = @(${'$'}profiles | Where-Object { [guid]${'$'}_.Guid -eq [guid]${'$'}env:OZERO_VPN_GUID })
                if (${'$'}matches.Count -ne 1 -or ${'$'}matches[0].Name -ne ${'$'}env:OZERO_VPN_NAME) {
                    throw 'Native VPN profile changed during disconnect'
                }
                if (${'$'}matches[0].ConnectionStatus -eq 'Disconnected') { break }
                Start-Sleep -Milliseconds 200
            } while (${'$'}deadline.Elapsed.TotalSeconds -lt 15)
            if (${'$'}matches[0].ConnectionStatus -ne 'Disconnected') { throw 'Native VPN disconnect timed out' }
    """.trimIndent() + "\n. {\n" + discover + "\n}\n" +
        "if (${'$'}unique.Count -ne 0) { throw 'Another native VPN became active during disconnect' }"

    fun <T> withHandover(consent: Boolean, onStage: (String) -> Unit = {}, start: () -> T): T {
        if (!System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) return start()
        return withRasProbe(consent, WindowsRasConnections::hasConnections, onStage, { script, environment ->
            val runner = WindowsRouteConfigurator.PowerShellRunner()
            if (script == disconnectScript) {
                runner.run(script, environment, timeout = Duration.ofSeconds(30))
            } else {
                runner.run(script, environment)
            }
        }, start)
    }

    internal fun <T> withRasProbe(
        consent: Boolean,
        hasConnections: () -> Boolean,
        onStage: (String) -> Unit,
        run: (String, Map<String, String>) -> String,
        start: () -> T,
    ): T {
        fun stage(value: String) {
            runCatching { onStage(value) }
        }
        val present = try {
            hasConnections()
        } catch (failure: Throwable) {
            stage("ras-probe-failed")
            throw failure
        }
        if (!present) {
            stage("ras-probe-empty")
            return start()
        }
        stage("ras-probe-present")
        return withHandover(consent, { script, environment ->
            try {
                run(script, environment)
            } catch (failure: Throwable) {
                val operation = when (script) {
                    discover -> "discovery"
                    disconnectScript -> "disconnect"
                    else -> "rollback"
                }
                stage("$operation-failed")
                throw failure
            }
        }, start)
    }

    internal fun <T> withHandover(
        consent: Boolean,
        run: (String, Map<String, String>) -> String,
        start: () -> T,
    ): T {
        val rollback = acquire(consent, run)
        try {
            return start()
        } catch (failure: Throwable) {
            throw rollback.onFailure(failure)
        }
    }

    private fun acquire(consent: Boolean, run: (String, Map<String, String>) -> String): Rollback {
        val records = run(discover, emptyMap()).lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        require(records.size <= 1) { "Ambiguous native VPN snapshot" }
        val snapshot = records.singleOrNull() ?: return Rollback {}
        val fields = snapshot.split('|')
        require(fields.size == 4 && fields[0] == "VPN") { "Invalid native VPN snapshot" }
        val name = String(Base64.getDecoder().decode(fields[1]), Charsets.UTF_8)
        require(name.isNotBlank() && !name.startsWith("/") && '\u0000' !in name) { "Invalid native VPN profile name" }
        if (!consent) {
            throw RouteConfigurationException(
                "A native Windows VPN owns the default route. Connect manually to hand over.",
            )
        }
        require(fields[2].equals("True", true) || fields[2].equals("False", true)) { "Invalid VPN credential state" }
        val remembered = fields[2].equals("True", ignoreCase = true)
        val rawGuid = fields[3].removeSurrounding("{", "}")
        val guid = java.util.UUID.fromString(rawGuid).toString()
        require(guid.equals(rawGuid, ignoreCase = true)) { "Invalid native VPN profile GUID" }
        val environment = mapOf("VPN_NAME" to name, "VPN_GUID" to guid)
        val rollback = Rollback {
            if (!remembered) {
                throw RouteConfigurationException(
                    "Previous Windows VPN was disconnected and requires manual reconnection",
                )
            }
            run(
                """
                    ${'$'}ErrorActionPreference = 'Stop'
                    ${'$'}profiles = @(Get-VpnConnection) + @(Get-VpnConnection -AllUserConnection)
                    ${'$'}matches = @(${'$'}profiles | Where-Object Name -eq ${'$'}env:OZERO_VPN_NAME)
                    if (${'$'}matches.Count -ne 1 -or -not ${'$'}matches[0].RememberCredential -or
                        [guid]${'$'}matches[0].Guid -ne [guid]${'$'}env:OZERO_VPN_GUID) { throw 'VPN profile unavailable' }
                    if (${'$'}matches[0].ConnectionStatus -ne 'Disconnected') { return }
                    ${'$'}other = @(${'$'}profiles | Where-Object ConnectionStatus -eq 'Connected')
                    if (${'$'}other.Count -ne 0) { throw 'Another VPN is connected' }
                    ${'$'}physical = @(Get-NetAdapter -Physical -ErrorAction Stop | Select-Object -ExpandProperty ifIndex)
                    ${'$'}routes = @(Get-NetRoute -PolicyStore ActiveStore -ErrorAction Stop | Where-Object {
                        ${'$'}_.DestinationPrefix -in @('0.0.0.0/0', '::/0', '0.0.0.0/1', '128.0.0.0/1', '::/1', '8000::/1') -and
                            ${'$'}_.InterfaceIndex -notin ${'$'}physical
                    })
                    if (${'$'}routes.Count -ne 0) { throw 'Another tunnel may be active' }
                    ${'$'}folder = if (${'$'}matches[0].AllUserConnection) { 'CommonApplicationData' } else { 'ApplicationData' }
                    ${'$'}book = Join-Path ([Environment]::GetFolderPath(${'$'}folder)) 'Microsoft\Network\Connections\Pbk\rasphone.pbk'
                    & (Join-Path ${'$'}env:SystemRoot 'System32\rasdial.exe') ${'$'}env:OZERO_VPN_NAME "/phonebook:${'$'}book" *> ${'$'}null
                    if (${'$'}LASTEXITCODE -ne 0) { throw 'Native VPN reconnect failed' }
                """.trimIndent(),
                environment,
            )
        }
        try {
            run(disconnectScript, environment)
        } catch (failure: Throwable) {
            throw rollback.onFailure(failure)
        }
        return rollback
    }

    class Rollback(private val restore: () -> Unit) {
        fun onFailure(failure: Throwable): Throwable {
            try {
                restore()
            } catch (recovery: Throwable) {
                return RouteConfigurationException(
                    "Windows VPN handover failed; the previous VPN may need manual reconnection",
                    failure,
                ).also { it.addSuppressed(recovery) }
            }
            return failure
        }
    }
}
