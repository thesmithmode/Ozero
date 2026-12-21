package ru.ozero.desktop.vpn.windows

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.routing.RouteConfigurationException

class WindowsRasConnectionsTest {
    @Test
    fun `only successful empty enumeration proves no connections`() {
        assertFalse(
            WindowsRasConnections.hasConnections { size, count ->
                assertEquals(0, size.value)
                assertEquals(0, count.value)
                0
            },
        )
        assertTrue(
            WindowsRasConnections.hasConnections { _, count ->
                count.value = 1
                0
            },
        )
        assertTrue(
            WindowsRasConnections.hasConnections { size, _ ->
                size.value = 2048
                603
            },
        )
    }

    @Test
    fun `enumeration errors and invalid results fail closed`() {
        assertThrows(RouteConfigurationException::class.java) {
            WindowsRasConnections.hasConnections { _, _ -> 5 }
        }
        assertThrows(RouteConfigurationException::class.java) {
            WindowsRasConnections.hasConnections { _, count ->
                count.value = -1
                0
            }
        }
        assertThrows(RouteConfigurationException::class.java) {
            WindowsRasConnections.hasConnections { size, _ ->
                size.value = -1
                0
            }
        }
    }

    @Test
    fun `empty RAS starts without PowerShell discovery`() {
        val stages = mutableListOf<String>()
        val result = WindowsNativeVpnHandover.withRasProbe(
            false, { false }, stages::add, { _, _ -> error("Unexpected discovery") },
        ) { "started" }
        assertEquals("started", result)
        assertEquals(listOf("ras-probe-empty"), stages)
    }

    @Test
    fun `probe failure prevents startup and reports only a stage`() {
        val stages = mutableListOf<String>()
        val failure = RouteConfigurationException("sensitive details")
        val actual = assertThrows(RouteConfigurationException::class.java) {
            WindowsNativeVpnHandover.withRasProbe(
                false, { throw failure }, stages::add, { _, _ -> error("Unexpected discovery") },
            ) { error("Unexpected startup") }
        }
        assertSame(failure, actual)
        assertEquals(listOf("ras-probe-failed"), stages)
    }

    @Test
    fun `possible RAS connections still require discovery and consent`() {
        val stages = mutableListOf<String>()
        val profile = "VPN|VGVzdA==|True|00000000-0000-0000-0000-000000000001"
        assertThrows(RouteConfigurationException::class.java) {
            WindowsNativeVpnHandover.withRasProbe(
                false, { true }, stages::add, { _, _ -> profile },
            ) { error("Unexpected startup") }
        }
        assertEquals(listOf("ras-probe-present"), stages)
    }

    @Test
    fun `discovery failures retain cause and report the operation`() {
        val stages = mutableListOf<String>()
        val failure = RouteConfigurationException("discovery")
        val actual = assertThrows(RouteConfigurationException::class.java) {
            WindowsNativeVpnHandover.withRasProbe(
                true, { true }, stages::add, { _, _ -> throw failure },
            ) { error("Unexpected startup") }
        }
        assertSame(failure, actual)
        assertEquals(listOf("ras-probe-present", "discovery-failed"), stages)
    }
}
