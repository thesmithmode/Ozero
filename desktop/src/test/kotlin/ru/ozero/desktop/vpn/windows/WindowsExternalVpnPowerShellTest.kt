package ru.ozero.desktop.vpn.windows

import java.util.Base64
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import ru.ozero.desktop.DesktopVpnRouteOwner

@EnabledOnOs(OS.WINDOWS)
class WindowsExternalVpnPowerShellTest {
    @Test
    fun `production script detects active split and default routes including RAS`() {
        val result = runFixture("normal")
        assertEquals(
            setOf(
                DesktopVpnRouteOwner("Work WG", "WireGuard Tunnel", 1),
                DesktopVpnRouteOwner("WARP", "Cloudflare WARP Interface", 3),
                DesktopVpnRouteOwner("Native VPN", "WAN Miniport", 4),
            ),
            result,
        )
    }

    @Test
    fun `failed route discovery is not accepted as an empty snapshot`() {
        assertThrows(IllegalStateException::class.java) { runFixture("failure") }
    }

    @Test
    fun `split RAS which the existing default route handover cannot handle is blocked manually`() {
        val owners = runFixture("split-ras")
        assertEquals(
            DesktopVpnRouteOwner("Native VPN", "WAN Miniport", 4),
            owners.single { it.interfaceName == "Native VPN" },
        )
    }

    @Test
    fun `a large number of routes produces one bounded row per adapter`() {
        assertEquals(
            setOf(DesktopVpnRouteOwner("Tailnet", "Tailscale Tunnel", 2)),
            runFixture("many"),
        )
    }

    @Test
    fun `tailscale CGNAT and fixed ULA are local while public adjacent ranges and exit routes remain visible`() {
        assertEquals(emptySet<DesktopVpnRouteOwner>(), runFixture("tailscale-local"))
        assertEquals(
            setOf(DesktopVpnRouteOwner("Tailnet", "Tailscale Tunnel", 2)),
            runFixture("tailscale-public-neighbor"),
        )
        assertEquals(
            setOf(DesktopVpnRouteOwner("Tailnet", "Tailscale Tunnel", 2)),
            runFixture("tailscale-exit"),
        )
    }

    private fun runFixture(mode: String): Set<DesktopVpnRouteOwner> {
        val fixture = fixture(mode)
        val encoded = Base64.getEncoder().encodeToString(fixture.toByteArray(Charsets.UTF_16LE))
        val output = BoundedProcessOutput.run(
            { ProcessBuilder("powershell.exe", "-NoProfile", "-NonInteractive", "-EncodedCommand", encoded).start() },
            timeoutMillis = 20_000,
            maximumOutputBytes = 65_536,
        ).trim()
        if (output.startsWith("fixture-error:")) error(output.removePrefix("fixture-error:"))
        return WindowsExternalVpnPreflight.parse(output)
    }

    private fun fixture(mode: String): String = fixtureHeader(mode) + "\n" + fixtureRoutes(mode)

    private fun fixtureHeader(mode: String): String =
        """
            ${'$'}ProgressPreference = 'SilentlyContinue'
            function Get-Command { param(${'$'}Name, ${'$'}Module, ${'$'}ErrorAction) return 'fixture' }
            function Get-VpnConnection { param([switch]${'$'}AllUserConnection, ${'$'}ErrorAction)
                if (!${'$'}AllUserConnection) {
                    [pscustomobject]@{ Name='Native VPN'; ConnectionStatus='Connected'
                        SplitTunneling=('$mode' -eq 'split-ras')
                        Guid='00000000-0000-0000-0000-000000000001' }
                }
            }
            function Get-NetIPInterface { param(${'$'}PolicyStore, ${'$'}ErrorAction)
                [pscustomobject]@{InterfaceIndex=4; InterfaceAlias='Native VPN'; AddressFamily='IPv4'
                    InterfaceMetric=5}
            }
            function Get-NetAdapter { param([switch]${'$'}IncludeHidden, ${'$'}ErrorAction)
                @(
                    [pscustomobject]@{ifIndex=1; Name='Work WG'; InterfaceDescription='WireGuard Tunnel'
                        InterfaceType=6; Status='Up'}
                    [pscustomobject]@{ifIndex=2; Name='Tailnet'; InterfaceDescription='Tailscale Tunnel'
                        InterfaceType=6; Status='Up'}
                    [pscustomobject]@{ifIndex=3; Name='WARP'; InterfaceDescription='Cloudflare WARP Interface'
                        InterfaceType=6; Status='Up'}
                    [pscustomobject]@{ifIndex=4; Name='Native VPN'; InterfaceDescription='WAN Miniport'
                        InterfaceType=23; Status='Up'}
                    [pscustomobject]@{ifIndex=5; Name='Idle'; InterfaceDescription='Wintun'
                        InterfaceType=131; Status='Up'}
                    [pscustomobject]@{ifIndex=6; Name='Down'; InterfaceDescription='Wintun'
                        InterfaceType=131; Status='Down'}
                )
            }
        """.trimIndent()

    private fun fixtureRoutes(mode: String): String =
        """
            function Get-NetRoute { param(${'$'}PolicyStore, ${'$'}ErrorAction)
                if ('$mode' -eq 'failure') { throw 'route lookup failed' }
                if ('$mode' -eq 'many') {
                    for (${'$'}i=0; ${'$'}i -lt 500; ${'$'}i++) {
                        [pscustomobject]@{ InterfaceIndex=2; DestinationPrefix='100.128.0.0/10'
                        AddressFamily='IPv4'
                        Protocol='NetMgmt' }
                    }
                    return
                }
                if ('$mode' -eq 'tailscale-local') {
                    return @(
                        [pscustomobject]@{ InterfaceIndex=2; DestinationPrefix='100.64.0.0/10'
                            AddressFamily='IPv4'; Protocol='NetMgmt' }
                        [pscustomobject]@{ InterfaceIndex=2; DestinationPrefix='fd7a:115c:a1e0::/48'
                            AddressFamily='IPv6'; Protocol='NetMgmt' }
                    )
                }
                if ('$mode' -eq 'tailscale-public-neighbor') {
                    return @(
                        [pscustomobject]@{ InterfaceIndex=2; DestinationPrefix='100.128.0.0/10'
                            AddressFamily='IPv4'; Protocol='NetMgmt' }
                        [pscustomobject]@{ InterfaceIndex=2; DestinationPrefix='fd7a:115c:a1e1::/48'
                            AddressFamily='IPv6'; Protocol='NetMgmt' }
                    )
                }
                if ('$mode' -eq 'tailscale-exit') {
                    return @(
                        [pscustomobject]@{ InterfaceIndex=2; DestinationPrefix='0.0.0.0/0'
                            AddressFamily='IPv4'; Protocol='NetMgmt' }
                        [pscustomobject]@{ InterfaceIndex=2; DestinationPrefix='::/0'
                            AddressFamily='IPv6'; Protocol='NetMgmt' }
                    )
                }
                @(
                    [pscustomobject]@{ InterfaceIndex=1; DestinationPrefix='0.0.0.0/1'
                        AddressFamily='IPv4'
                        Protocol='NetMgmt' }
                    [pscustomobject]@{ InterfaceIndex=2; DestinationPrefix='100.64.0.0/10'
                        AddressFamily='IPv4'
                        Protocol='NetMgmt' }
                    [pscustomobject]@{ InterfaceIndex=2; DestinationPrefix='fd7a:115c:a1e0::/48'
                        AddressFamily='IPv6'
                        Protocol='NetMgmt' }
                    [pscustomobject]@{ InterfaceIndex=3; DestinationPrefix='::/0'
                        AddressFamily=23
                        Protocol='NetMgmt' }
                    [pscustomobject]@{ InterfaceIndex=4; DestinationPrefix='0.0.0.0/0'
                        AddressFamily='IPv4'
                        Protocol='NetMgmt' }
                    [pscustomobject]@{ InterfaceIndex=5; DestinationPrefix='fe80::/64'
                        AddressFamily='IPv6'
                        Protocol='NetMgmt' }
                    [pscustomobject]@{ InterfaceIndex=6; DestinationPrefix='0.0.0.0/0'
                        AddressFamily='IPv4'
                        Protocol='NetMgmt' }
                )
            }
            try { & {
                ${WindowsExternalVpnPreflight.script.prependIndent("            ").trimStart()}
            } } catch { [Console]::Out.Write('fixture-error:' + ${'$'}_.Exception.Message) }
        """.trimIndent()
}
