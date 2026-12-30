package ru.ozero.desktop

import java.io.ByteArrayOutputStream
import java.io.PrintStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.api.parallel.Resources
import ru.ozero.desktop.InstalledLinuxVpnHandoverSmokeTest.Ports

class InstalledLinuxVpnHandoverRestorationTest {
    @Test
    fun `a transient inspection failure after a confirmed stop leaves competitor stopped`() {
        val ports = Ports().apply { unknownOnceAfterStop = true }
        assertThrows(IllegalStateException::class.java) {
            runBlocking { InstalledLinuxHandoverScenario(ports).runScenarios() }
        }
        assertFalse(ports.active)
        assertEquals(null, ports.owner)
        assertEquals(1, ports.events.count { it == "stop" })
        assertEquals(0, ports.events.count { it == "foreign-start" })
    }

    @Test
    fun `failed restoration is reported without repeating the command`() {
        val ports = Ports().apply { failConnectCommand = 1 }
        assertThrows(IllegalStateException::class.java) {
            runBlocking { InstalledLinuxHandoverScenario(ports).runScenarios() }
        }
        assertEquals(1, ports.events.count { it == "foreign-start" })
        assertFalse(ports.active)
        assertEquals(null, ports.owner)
    }

    @Test
    fun `stop requires confirmed route ownership and real uplink traffic`() {
        for (ports in listOf(
            Ports().apply { failStopAt = 1 },
            Ports().apply { unconfirmedStopAt = 1 },
            Ports().apply { unknownAfterStop = true },
            Ports().apply { badUplink = true },
        )) {
            assertThrows(IllegalStateException::class.java) {
                runBlocking { InstalledLinuxHandoverScenario(ports).runScenarios() }
            }
            assertFalse(ports.events.contains("stop-restore"))
            assertFalse(ports.events.contains("rollback"))
        }
    }

    @Test
    fun `failed yield never reconnects the old VPN after the new owner disappears`() {
        val ports = Ports().apply {
            failStopAt = 2
            removeForeignOnStopFailure = true
        }
        assertThrows(IllegalStateException::class.java) {
            runBlocking { InstalledLinuxHandoverScenario(ports).runScenarios() }
        }
        assertEquals(1, ports.events.count { it == "yield" })
        assertEquals(3, ports.events.count { it == "stop" })
        assertEquals(3, ports.events.count { it == "foreign-start" })
        assertFalse(ports.active)
        assertEquals(null, ports.owner)
    }

    @Test
    @ResourceLock(Resources.SYSTEM_OUT)
    fun `failed final restoration checks never reclaim a yielded session`() {
        val cases = listOf(
            Triple(Ports().apply { rejectDisconnectAfterYield = true }, "foreign0", "final-dispatch"),
            Triple(Ports().apply { retainForeignAfterYield = true }, "foreign0", "final-owner"),
            Triple(Ports().apply { badUplinkAfterYield = true }, null, "final-uplink"),
            Triple(Ports().apply { badIpv6AfterYield = true }, null, "final-ipv6"),
        )
        for ((ports, expectedOwner, marker) in cases) {
            val output = ByteArrayOutputStream()
            val original = System.out
            try {
                System.setOut(PrintStream(output))
                assertThrows(IllegalStateException::class.java) {
                    runBlocking { InstalledLinuxHandoverScenario(ports).runScenarios() }
                }
            } finally {
                System.setOut(original)
            }
            assertTrue("OZERO_HANDOVER_APP_ERROR $marker" in output.toString().lineSequence())
            assertEquals(1, ports.events.count { it == "yield" })
            assertEquals(2, ports.events.count { it == "stop" })
            assertEquals(3, ports.events.count { it == "foreign-start" })
            assertEquals("foreign-stop", ports.events.last())
            assertEquals(expectedOwner, ports.owner?.interfaceName)
            assertFalse(ports.active)
        }
    }

    @Test
    fun `a new owner after stop prevents restoration of the previous VPN`() {
        val ports = Ports().apply { replaceAfterStop = true }
        assertThrows(IllegalStateException::class.java) {
            runBlocking { InstalledLinuxHandoverScenario(ports).runScenarios() }
        }
        assertEquals(1, ports.events.count { it == "stop" })
        assertFalse(ports.events.contains("foreign-start"))
        assertEquals("other0", ports.owner?.interfaceName)
    }

    @Test
    fun `accepted restoration without a route is reported and never retried`() {
        val ports = Ports().apply { dropConnectCommand = 1 }
        assertThrows(IllegalStateException::class.java) {
            runBlocking { InstalledLinuxHandoverScenario(ports).runScenarios() }
        }
        assertEquals(1, ports.events.count { it == "foreign-start" })
        assertFalse(ports.active)
        assertEquals(null, ports.owner)
    }

    @Test
    fun `route takeover cannot disconnect a replaced session`() {
        val ports = Ports().apply { replaceDuringTakeover = true }
        assertThrows(IllegalStateException::class.java) {
            runBlocking { InstalledLinuxHandoverScenario(ports).runScenarios() }
        }
        assertFalse(ports.events.contains("yield"))
        assertEquals(1, ports.events.count { it == "stop" })
        assertEquals("foreign0", ports.owner?.interfaceName)
    }

    @Test
    fun `cancelled takeover cleans up without changing the new owner`() {
        val ports = Ports().apply { cancelConfirmation = true }
        assertThrows(CancellationException::class.java) {
            runBlocking { InstalledLinuxHandoverScenario(ports).runScenarios() }
        }
        assertFalse(ports.events.contains("yield"))
        assertEquals(2, ports.events.count { it == "stop" })
        assertEquals("foreign0", ports.owner?.interfaceName)
        assertFalse(ports.active)
    }

    @Test
    fun `foreign traffic is checked at baseline and after each restoration`() {
        for (failureAt in 1..4) {
            val ports = Ports().apply { foreignTrafficFailureAt = failureAt }
            assertThrows(IllegalStateException::class.java) {
                runBlocking { InstalledLinuxHandoverScenario(ports).runScenarios() }
            }
            assertFalse(ports.active)
            assertEquals("foreign0", ports.owner?.interfaceName)
            assertEquals(failureAt - 1, ports.events.count { it == "foreign-stop" })
        }
    }

    @Test
    fun `policy changes during rollback or takeover prevent further switching`() {
        for (failureAt in listOf(2, 4, 5)) {
            val ports = Ports().apply { policyFailureAt = failureAt }
            assertThrows(IllegalStateException::class.java) {
                runBlocking { InstalledLinuxHandoverScenario(ports).runScenarios() }
            }
            assertFalse(ports.active)
            val expectedStops = if (failureAt == 2) 2 else failureAt - 1
            assertEquals(expectedStops, ports.events.count { it == "foreign-stop" })
            if (failureAt == 5) {
                assertEquals(null, ports.owner)
            } else {
                assertEquals("foreign0", ports.owner?.interfaceName)
            }
        }
    }
}
