package ru.ozero.desktop

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome

class InstalledLinuxHandoverFailureBoundaryTest {
    private fun ports() = InstalledLinuxVpnHandoverSmokeTest.Ports()

    @Test
    fun `unconfirmed retry outcomes never restore over a possibly live tunnel`() {
        val outcomes = listOf(
            DesktopEngineStartOutcome.Failed(false, "Cleanup unconfirmed"),
            DesktopEngineStartOutcome.Cancelled,
            DesktopEngineStartOutcome.Rejected,
        )
        for (outcome in outcomes) {
            val base = ports().apply { failedStart = true }
            val probe = object : InstalledLinuxHandoverPorts by base {
                override suspend fun connect(): DesktopEngineStartOutcome {
                    base.connect()
                    return outcome
                }
            }
            assertThrows(IllegalStateException::class.java) {
                runBlocking { InstalledLinuxHandoverScenario(probe).runScenarios() }
            }
            assertEquals(1, base.events.count { it == "start" })
            assertFalse("foreign-start" in base.events)
            assertFalse("stop" in base.events)
            assertEquals(null, base.owner)
        }
    }

    @Test
    fun `rollback probe rejects unknown or replaced routes without restoring over them`() {
        for (replacement in listOf(false, true)) {
            val base = ports()
            var injected = false
            val probe = object : InstalledLinuxHandoverPorts by base {
                override fun snapshot(): Set<DesktopVpnRouteOwner>? {
                    val stoppedTwice = base.events.count { it == "foreign-stop" } == 2
                    val rollback = "stop-restore" in base.events && stoppedTwice && base.owner == null
                    if (!injected && rollback) {
                        injected = true
                        if (!replacement) return null
                        base.owner = DesktopVpnRouteOwner("other0", "Other")
                    }
                    return base.snapshot()
                }
            }
            assertThrows(IllegalStateException::class.java) {
                runBlocking { InstalledLinuxHandoverScenario(probe).runScenarios() }
            }
            assertTrue(injected)
            assertEquals(1, base.events.count { it == "start" })
            assertEquals(1, base.events.count { it == "stop" })
            assertEquals(1, base.events.count { it == "foreign-start" })
            assertEquals(if (replacement) "other0" else null, base.owner?.interfaceName)
            assertFalse("rollback" in base.events)
        }
    }

    @Test
    fun `takeover confirmation rechecks the current session before yielding`() {
        val base = ports()
        val probe = object : InstalledLinuxHandoverPorts by base {
            override fun currentOwner(): Boolean {
                if (base.events.count { it == "foreign-start" } == 3) base.current = false
                return base.currentOwner()
            }
        }
        assertThrows(IllegalStateException::class.java) {
            runBlocking { InstalledLinuxHandoverScenario(probe).runScenarios() }
        }
        assertFalse("yield" in base.events)
        assertEquals(1, base.events.count { it == "stop" })
        assertEquals(3, base.events.count { it == "foreign-start" })
        assertEquals("foreign0", base.owner?.interfaceName)
        assertTrue(base.active)
        assertFalse(base.current)
    }

    @Test
    fun `takeover dispatch and route failures restore only after stopping the owned tunnel`() {
        for (base in listOf(ports().apply { failConnectCommand = 3 }, ports().apply { dropConnectCommand = 3 })) {
            assertThrows(IllegalStateException::class.java) {
                runBlocking { InstalledLinuxHandoverScenario(base).runScenarios() }
            }
            assertFalse("yield" in base.events)
            assertEquals(2, base.events.count { it == "stop" })
            assertEquals(4, base.events.count { it == "foreign-start" })
            assertEquals("foreign0", base.owner?.interfaceName)
            assertFalse(base.active)
        }
    }

    @Test
    fun `yield with unconfirmed stop leaves the new owner untouched`() {
        val base = ports().apply { unconfirmedStopAt = 2 }
        assertThrows(IllegalStateException::class.java) {
            runBlocking { InstalledLinuxHandoverScenario(base).runScenarios() }
        }
        assertEquals(1, base.events.count { it == "yield" })
        assertEquals(2, base.events.count { it == "stop" })
        assertEquals(3, base.events.count { it == "foreign-start" })
        assertEquals("foreign0", base.owner?.interfaceName)
        assertFalse(base.active)
    }

    @Test
    fun `final owner verification distinguishes unknown routes from empty routes`() {
        for (alwaysUnknown in listOf(false, true)) {
            val base = ports()
            var unknownReads = 0
            val probe = object : InstalledLinuxHandoverPorts by base {
                override fun snapshot(): Set<DesktopVpnRouteOwner>? {
                    val final = base.events.lastOrNull() == "foreign-stop" && "yield" in base.events
                    if (final && (alwaysUnknown || unknownReads == 0)) {
                        unknownReads++
                        return null
                    }
                    return base.snapshot()
                }
            }
            if (alwaysUnknown) {
                val failure = assertThrows(IllegalStateException::class.java) {
                    runBlocking { InstalledLinuxHandoverScenario(probe).runScenarios() }
                }
                assertEquals("Unexpected external VPN route owner", failure.message)
                assertEquals(60, unknownReads)
            } else {
                runBlocking { InstalledLinuxHandoverScenario(probe).runScenarios() }
                assertEquals(1, unknownReads)
            }
            assertEquals(1, base.events.count { it == "yield" })
            assertEquals(3, base.events.count { it == "foreign-start" })
            assertEquals(null, base.owner)
            assertFalse(base.active)
        }
    }

    @Test
    fun `cleanup restoration failure remains suppressed behind the traffic failure`() {
        for (base in listOf(
            ports().apply {
                failDns = true
                failConnectCommand = 1
            },
            ports().apply {
                failDns = true
                dropConnectCommand = 1
            },
        )) {
            val failure = assertThrows(IllegalStateException::class.java) {
                runBlocking { InstalledLinuxHandoverScenario(base).runScenarios() }
            }
            assertEquals("DNS failed", failure.message)
            assertEquals(1, failure.suppressed.size)
            assertTrue(failure.suppressed.single() is IllegalStateException)
            assertEquals(1, base.events.count { it == "stop" })
            assertEquals(1, base.events.count { it == "foreign-start" })
            assertEquals(null, base.owner)
            assertFalse(base.active)
        }
    }

    @Test
    fun `unknown route during cleanup never dispatches a restore`() {
        val base = ports().apply { failDns = true }
        val probe = object : InstalledLinuxHandoverPorts by base {
            override fun snapshot(): Set<DesktopVpnRouteOwner>? {
                if ("stop" in base.events && !base.active && base.owner == null) return null
                return base.snapshot()
            }
        }
        val failure = assertThrows(IllegalStateException::class.java) {
            runBlocking { InstalledLinuxHandoverScenario(probe).runScenarios() }
        }
        assertEquals("DNS failed", failure.message)
        assertEquals(0, failure.suppressed.size)
        assertEquals(1, base.events.count { it == "stop" })
        assertFalse("foreign-start" in base.events)
        assertEquals(null, base.owner)
        assertFalse(base.active)
    }
}
