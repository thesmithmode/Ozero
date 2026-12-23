package ru.ozero.desktop.vpn.windows

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import ru.ozero.desktop.vpn.routing.RouteConfigurationException
import ru.ozero.desktop.vpn.routing.WindowsRouteConfigurator

class WindowsNativeVpnHandoverTest {
    private val profile = "VPN|VGVzdA==|True|00000000-0000-0000-0000-000000000001"

    @Test
    fun `no native VPN starts without changing network state`() {
        val calls = mutableListOf<String>()
        val result = WindowsNativeVpnHandover.withHandover(false, { script, environment ->
            calls += script
            assertTrue(environment.isEmpty())
            ""
        }) { "started" }
        assertEquals("started", result)
        assertEquals(1, calls.size)
    }

    @Test
    fun `native VPN requires consent before disconnect`() {
        val calls = mutableListOf<String>()
        assertThrows(RouteConfigurationException::class.java) {
            WindowsNativeVpnHandover.withHandover(false, { script, _ ->
                calls += script
                profile
            }) { error("unexpected start") }
        }
        assertEquals(1, calls.size)
    }

    @Test
    fun `ambiguous and malformed snapshots never disconnect`() {
        val snapshots = listOf(
            "$profile\n$profile",
            "unexpected",
            "VPN|bad",
            profile.replace("True", "unknown"),
            profile.replace("00000000-0000-0000-0000-000000000001", "1-1-1-1-1"),
        )
        for (snapshot in snapshots) {
            val calls = mutableListOf<String>()
            assertThrows(IllegalArgumentException::class.java) {
                WindowsNativeVpnHandover.withHandover(true, { script, _ ->
                    calls += script
                    snapshot
                }) { error("unexpected start") }
            }
            assertEquals(1, calls.size)
        }
    }

    @Test
    fun `successful handover does not reconnect the previous VPN`() {
        val calls = mutableListOf<Pair<String, Map<String, String>>>()
        val result = WindowsNativeVpnHandover.withHandover(true, { script, environment ->
            calls += script to environment
            if (calls.size == 1) profile else ""
        }) { "started" }
        assertEquals("started", result)
        assertEquals(2, calls.size)
        assertEquals(WindowsNativeVpnHandover.disconnectScript, calls[1].first)
        assertEquals("Test", calls[1].second["VPN_NAME"])
    }

    @Test
    fun `failed startup reconnects only the captured profile`() {
        val calls = mutableListOf<Pair<String, Map<String, String>>>()
        val failure = IllegalStateException("startup")
        val actual = assertThrows(IllegalStateException::class.java) {
            WindowsNativeVpnHandover.withHandover(true, { script, environment ->
                calls += script to environment
                if (calls.size == 1) profile else ""
            }) { throw failure }
        }
        assertSame(failure, actual)
        assertEquals(3, calls.size)
        assertEquals(calls[1].second, calls[2].second)
        assertTrue(calls[2].first.contains("VPN_GUID"))
        assertTrue(calls[2].first.contains("rasdial.exe"))
    }

    @Test
    fun `failed disconnect attempts restoration and preserves the failure`() {
        val calls = mutableListOf<Pair<String, Map<String, String>>>()
        val failure = IllegalStateException("disconnect")
        val actual = assertThrows(IllegalStateException::class.java) {
            WindowsNativeVpnHandover.withHandover(true, { script, environment ->
                calls += script to environment
                when (calls.size) {
                    1 -> profile
                    2 -> throw failure
                    else -> ""
                }
            }) { error("unexpected start") }
        }
        assertSame(failure, actual)
        assertEquals(3, calls.size)
        assertEquals(calls[1].second, calls[2].second)
    }

    @Test
    fun `startup failure without saved credentials reports manual recovery`() {
        val calls = mutableListOf<String>()
        val failure = IllegalStateException("startup")
        val actual = assertThrows(RouteConfigurationException::class.java) {
            WindowsNativeVpnHandover.withHandover(true, { script, _ ->
                calls += script
                if (calls.size == 1) profile.replace("True", "False") else ""
            }) { throw failure }
        }
        assertSame(failure, actual.cause)
        assertEquals(1, actual.suppressed.size)
        assertEquals(2, calls.size)
    }

    @Test
    fun `disconnect script separates discovery from identity validation`() {
        val script = WindowsNativeVpnHandover.disconnectScript
        assertTrue(script.startsWith(". {\n"))
        assertTrue(script.contains("\n}\nif ("))
        assertTrue(script.indexOf("Native VPN changed") > script.indexOf("\n}\nif ("))
        assertTrue(script.contains("}\nif ("))
        assertTrue(script.contains("OZERO_VPN_GUID"))
        assertTrue(script.indexOf("OZERO_VPN_GUID") < script.indexOf("rasdial.exe"))
        assertTrue(script.indexOf("ConnectionStatus -eq 'Disconnected'") > script.indexOf("rasdial.exe"))
        assertTrue(script.contains("Native VPN disconnect timed out"))
        assertTrue(script.contains("Native VPN profile changed during disconnect"))
    }

    @Test
    fun `route discovery stops on read errors and repeats before and after disconnect`() {
        var discovery = ""
        WindowsNativeVpnHandover.withHandover(false, { script, _ ->
            discovery = script
            ""
        }) { Unit }
        val routeQuery = "Get-NetRoute -PolicyStore ActiveStore -ErrorAction Stop"
        val interfaceQuery = "Get-NetIPInterface -PolicyStore ActiveStore -ErrorAction Stop"
        assertTrue(discovery.contains(routeQuery))
        assertTrue(discovery.contains(interfaceQuery))
        val safeCatch = Regex("catch\\s*\\{\\s*throw 'Native VPN route inspection failed'\\s*}")
        assertTrue(safeCatch.containsMatchIn(discovery))
        assertTrue(discovery.contains("[string]\$_.AddressFamily"))
        assertTrue(discovery.contains("\$_.DestinationPrefix -eq \$prefix"))
        val script = WindowsNativeVpnHandover.disconnectScript
        val disconnect = script.indexOf("rasdial.exe")
        assertTrue(script.indexOf(routeQuery) in 0 until disconnect)
        assertTrue(script.lastIndexOf(routeQuery) > disconnect)
        assertTrue(script.indexOf("Native VPN changed") < disconnect)
    }

    @Test
    fun `discovery failure does not start or disconnect`() {
        val failure = RouteConfigurationException("Native VPN route inspection failed")
        var calls = 0
        val actual = assertThrows(RouteConfigurationException::class.java) {
            WindowsNativeVpnHandover.withHandover(true, { _, _ ->
                calls++
                throw failure
            }) { error("Unexpected startup") }
        }
        assertSame(failure, actual)
        assertEquals(1, calls)
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `route inspection distinguishes absent routes from query failures`() {
        var discovery = ""
        WindowsNativeVpnHandover.withHandover(false, { script, _ ->
            discovery = script
            ""
        }) { Unit }
        val checkCommand = "Get-Command Get-VpnConnection -Module VpnClient -ErrorAction SilentlyContinue"
        assertTrue(discovery.contains(checkCommand))
        val runner = WindowsRouteConfigurator.PowerShellRunner()
        fun inspect(routeBody: String): String {
            val mocks = """
                function Get-VpnConnection {
                    [CmdletBinding()] param([switch]${'$'}AllUserConnection)
                    if (-not ${'$'}AllUserConnection) {
                        [pscustomobject]@{
                            Name = 'Test'; ConnectionStatus = 'Connected'; SplitTunneling = ${'$'}false
                            RememberCredential = ${'$'}true; Guid = '00000000-0000-0000-0000-000000000001'
                        }
                    }
                }
                function Get-NetRoute {
                    [CmdletBinding()] param([string]${'$'}PolicyStore)
                    ${routeBody}
                }
                function Get-NetIPInterface {
                    [CmdletBinding()] param([string]${'$'}PolicyStore)
                    foreach (${'$'}family in @(2, 23)) {
                        [pscustomobject]@{
                            AddressFamily = ${'$'}family; InterfaceIndex = 10
                            InterfaceMetric = 1; InterfaceAlias = 'Test'
                        }
                    }
                }
            """.trimIndent()
            return runner.run(mocks + "\n" + discovery.replace(checkCommand, "\$true"), emptyMap())
        }
        assertEquals("", inspect(""))
        val families = listOf("'IPv4'" to "0.0.0.0/0", "'IPv6'" to "::/0", "2" to "0.0.0.0/0", "23" to "::/0")
        for ((family, prefix) in families) {
            val route = "[pscustomobject]@{ AddressFamily = $family; DestinationPrefix = '$prefix'; " +
                "InterfaceIndex = 10; RouteMetric = 1 }"
            assertEquals(profile, inspect(route))
        }
        val failure = assertThrows(RouteConfigurationException::class.java) {
            inspect("throw 'private route failure'")
        }
        assertTrue(failure.message.orEmpty().startsWith("Windows route command failed with status "))
        assertTrue(!failure.message.orEmpty().contains("private route failure"))
    }

    @Test
    fun `successful restoration preserves startup failure`() {
        val startup = IllegalStateException("startup")
        var restored = false
        val rollback = WindowsNativeVpnHandover.Rollback { restored = true }

        assertSame(startup, rollback.onFailure(startup))
        assertEquals(true, restored)
    }

    @Test
    fun `failed restoration reports manual recovery and retains both failures`() {
        val startup = IllegalStateException("startup")
        val recovery = IllegalStateException("recovery")
        val failure = WindowsNativeVpnHandover.Rollback { throw recovery }.onFailure(startup)

        assertSame(startup, failure.cause)
        assertSame(recovery, failure.suppressed.single())
        assertEquals(true, failure.message.orEmpty().contains("manual reconnection"))
    }
}
