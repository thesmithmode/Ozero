package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.warp.DesktopWarpConnection.StartupOutcome

class DesktopWindowsRollbackSmokeTest {
    private class Probe {
        val stages = mutableListOf<String>()
        var queries = 0
        var starts = 0
        var closes = 0
        var failFirstClose = false
        var tunnel: String? = "ozero123456789"
        var initial = emptyList<String>()
        var active = listOf("192.0.2.77/32|ozero")
        var restored = emptyList<String>()
        var servicePresent = true
        var serviceLeaked = false
        var startupFailure = false

        fun run() = DesktopWindowsPackageSmoke.verifyInstalledWarpFailureRollback(
            reportStage = { stages += it },
            snapshot = { prefixes ->
                assertTrue(prefixes.containsAll(listOf("192.0.2.77/32", "198.51.100.1/32")))
                when (++queries) {
                    1 -> initial
                    2 -> active
                    3 -> restored
                    else -> error("unexpected snapshot")
                }
            },
            serviceExists = { name ->
                assertEquals(tunnel, name)
                if (closes == 0) servicePresent else serviceLeaked
            },
            startup = { _, bypassLan ->
                assertTrue(!bypassLan)
                starts++
                if (startupFailure) {
                    StartupOutcome.Failed(IllegalStateException("broker unavailable"))
                } else {
                    StartupOutcome.Started(
                        AutoCloseable {
                            closes++
                            if (failFirstClose && closes == 1) error("temporary stop failure")
                        },
                        tunnel,
                    )
                }
            },
        )
    }

    @Test
    fun `rollback holds the failed lease until routes have been observed then closes once`() {
        val probe = Probe()
        probe.run()
        assertEquals(3, probe.queries)
        assertEquals(1, probe.starts)
        assertEquals(1, probe.closes)
        assertTrue("package:warp-rollback-failure-injected" in probe.stages)
    }

    @Test
    fun `conflicting initial route blocks startup`() {
        val probe = Probe().apply { initial = active }
        val error = assertThrows(IllegalStateException::class.java) { probe.run() }
        assertTrue(error.message.orEmpty().contains("already exist"))
        assertEquals(0, probe.starts)
    }

    @Test
    fun `production failure never counts as injected rollback`() {
        val probe = Probe().apply { startupFailure = true }
        assertThrows(IllegalStateException::class.java) { probe.run() }
        assertTrue("package:warp-rollback-production-start-failed" in probe.stages)
        assertEquals(0, probe.closes)
    }

    @Test
    fun `missing service or tunnel identity still releases the session`() {
        for (probe in listOf(Probe().apply { tunnel = null }, Probe().apply { servicePresent = false })) {
            assertThrows(IllegalStateException::class.java) { probe.run() }
            assertTrue("package:warp-rollback-service-verification-failed" in probe.stages)
            assertEquals(1, probe.closes)
        }
    }

    @Test
    fun `missing active routes leaked routes and surviving services fail independently`() {
        val cases = listOf(
            Probe().apply { active = listOf("198.51.100.1/32|eth") } to "did not install",
            Probe().apply { restored = active } to "did not restore",
            Probe().apply { serviceLeaked = true } to "left its AmneziaWG",
        )
        for ((probe, reason) in cases) {
            val failure = assertThrows(IllegalStateException::class.java) { probe.run() }
            assertTrue(failure.message.orEmpty().contains(reason), failure.message)
            assertEquals(1, probe.closes)
        }
    }

    @Test
    fun `final cleanup retries a failed stop without reporting a successful rollback`() {
        val probe = Probe().apply { failFirstClose = true }
        val failure = assertThrows(IllegalStateException::class.java) { probe.run() }
        assertEquals("The installed WARP connection could not roll back its failed-start lease", failure.message)
        assertEquals(2, probe.closes)
        assertEquals(2, probe.queries)
        assertTrue("package:warp-rollback-phase-stop-failed-start-lease" in probe.stages)
        assertTrue("package:warp-rollback-phase-stopped-state-check" !in probe.stages)
        assertTrue("package:warp-rollback-phase-final-cleanup-failed" !in probe.stages)
    }
}
