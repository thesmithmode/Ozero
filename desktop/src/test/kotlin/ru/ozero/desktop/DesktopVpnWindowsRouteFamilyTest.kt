package ru.ozero.desktop

import java.util.Base64
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import ru.ozero.desktop.vpn.windows.BoundedProcessOutput

@EnabledOnOs(OS.WINDOWS)
class DesktopVpnWindowsRouteFamilyTest {
    private val owner = setOf(DesktopVpnRouteOwner("Tunnel42", "Wintun", 42))

    @Test
    fun `unreachable IPv6 with only a link local route preserves the IPv4 owner`() {
        assertEquals(owner, snapshot("@(42,'0.0.0.0/0'),@(42,'fe80::/64')", "no-v6"))
    }

    @Test
    fun `complementary prefixes on different adapters cannot trigger a probe`() {
        val routes = "@(42,'0.0.0.0/0'),@(42,'::/1'),@(43,'8000::/1')"
        assertEquals(owner, snapshot(routes, "no-v6"))
    }

    @Test
    fun `a full mixed IPv6 default is detected even without public IPv4`() {
        val routes = "@(42,'10.0.0.0/8'),@(42,'8000::/2'),@(42,'::/1'),@(42,'c000::/2')"
        assertEquals(owner, snapshot(routes, "no-v4"))
    }

    @Test
    fun `an unavailable lookup on a real IPv6 default invalidates the entire snapshot`() {
        val failure = assertThrows(IllegalStateException::class.java) {
            snapshot("@(42,'0.0.0.0/0'),@(42,'::/0')", "no-v6")
        }
        assertEquals("fixture: IPv6 unavailable", failure.message)
    }

    @Test
    fun `disagreeing public lookups on a split default still fail closed`() {
        val failure = assertThrows(IllegalStateException::class.java) {
            snapshot("@(42,'::/1'),@(42,'8000::/1')", "diverge")
        }
        assertEquals("VPN route selection is ambiguous", failure.message)
    }

    @Test
    fun `numeric and named address families select both defaults`() {
        val routes = "@(42,'0.0.0.0/0'),@(42,'::/1'),@(42,'8000::/1')"
        assertEquals(owner, snapshot(routes, "normal", true))
        assertThrows(IllegalStateException::class.java) { snapshot(routes, "no-v6", true) }
        assertThrows(IllegalStateException::class.java) { snapshot(routes, "no-v4", true) }
    }

    @Test
    fun `numeric families reject divergent lookup and ignore incomplete defaults`() {
        assertEquals(owner, snapshot("@(42,'0.0.0.0/0'),@(42,'fe80::/64')", "no-v6", true))
        assertThrows(IllegalStateException::class.java) {
            snapshot("@(42,'::/1'),@(42,'8000::/1')", "diverge", true)
        }
    }

    @Test
    fun `unknown address families invalidate the snapshot`() {
        val failure = assertThrows(IllegalStateException::class.java) {
            snapshot("@(42,'0.0.0.0/0'),@(42,'::/0')", "unknown", true)
        }
        assertEquals("Unknown route address family", failure.message)
    }

    private fun snapshot(
        routes: String,
        mode: String,
        numeric: Boolean = false,
    ): Set<DesktopVpnRouteOwner> = DesktopVpnRoutes.windows { arguments ->
        // Run the production script in a fresh interpreter; all three network cmdlets are fixtures.
        val script = """
            ${'$'}ProgressPreference = 'SilentlyContinue'
            function Get-NetAdapter { param([switch]${'$'}IncludeHidden)
                foreach (${'$'}index in @(42, 43)) {
                    [pscustomobject]@{
                        ifIndex=${'$'}index; Name=('Tunnel'+${'$'}index)
                        InterfaceDescription='Wintun'; InterfaceType=131; Status='Up'
                    }
                }
            }
            function Get-NetRoute { param(${'$'}PolicyStore)
                foreach (${'$'}row in @($routes)) {
                    ${'$'}family = if (${'$'}row[1].Contains(':')) { 'IPv6' } else { 'IPv4' }
                    if ('$numeric' -eq 'true') {
                        ${'$'}family = if (${'$'}family -eq 'IPv6') { 23 } else { 2 }
                    }
                    if ('$mode' -eq 'unknown') { ${'$'}family = 99 }
                    [pscustomobject]@{
                        InterfaceIndex=${'$'}row[0]; DestinationPrefix=${'$'}row[1]; AddressFamily=${'$'}family
                    }
                }
            }
            function Find-NetRoute { param(${'$'}RemoteIPAddress, ${'$'}ErrorAction)
                ${'$'}v6 = ${'$'}RemoteIPAddress.Contains(':')
                if (${'$'}v6 -and '$mode' -eq 'no-v6') { throw 'fixture: IPv6 unavailable' }
                if (!${'$'}v6 -and '$mode' -eq 'no-v4') { throw 'fixture: IPv4 unavailable' }
                ${'$'}index = if ('$mode' -eq 'diverge' -and ${'$'}RemoteIPAddress -eq '2620:fe::fe') { 43 } else { 42 }
                [pscustomobject]@{ DestinationPrefix='fixture'; InterfaceIndex=${'$'}index }
            }
            try { & {
                ${arguments.last()}
            } } catch { [Console]::Out.Write('fixture-error:' + ${'$'}_.Exception.Message) }
        """.trimIndent()
        val encoded = Base64.getEncoder().encodeToString(script.toByteArray(Charsets.UTF_16LE))
        val command = arguments.take(3) + listOf("-EncodedCommand", encoded)
        val output = BoundedProcessOutput.run(
            { ProcessBuilder(command).redirectErrorStream(true).start() },
            timeoutMillis = 20_000,
            maximumOutputBytes = 65_536,
        ).trim()
        if (output.startsWith("fixture-error:")) error(output.removePrefix("fixture-error:"))
        output
    }
}
