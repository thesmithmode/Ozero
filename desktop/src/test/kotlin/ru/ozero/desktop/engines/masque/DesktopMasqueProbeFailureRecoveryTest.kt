package ru.ozero.desktop.engines.masque

import java.nio.file.Files
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

internal class DesktopMasqueProbeFailureRecoveryTest : DesktopMasqueLifecycleFixture() {
    @Test
    fun `a denied readiness probe releases the child before a subsequent start`() {
        val first = FakeProcess(forceAfter = 1)
        val second = FakeProcess(forceAfter = 1)
        var launches = 0
        var denyProbe = true
        val runtime = DesktopMasqueRuntime(
            launch = { _, _, marker ->
                publishTestMasqueReady(marker)
                if (launches++ == 0) first else second
            },
            allocateLoopbackPort = { 43_124 },
            nanoTime = { 0L },
            sleep = { error("Unexpected readiness delay") },
            readinessProbe = {
                if (denyProbe) throw SecurityException("Socket permission denied")
                true
            },
        )
        val adapter = adapter(runtime)
        try {
            val failure = assertThrows(SecurityException::class.java) {
                adapter.start(DesktopMasqueLifecycleFixture.PROFILE_JSON, MasqueTransport.AUTO)
            }
            assertEquals("Socket permission denied", failure.message)
            assertEquals(1, launches)
            assertFalse(first.isAlive)
            assertFalse(adapter.isReady())
            assertTrue(Files.list(privateRoot()).use { it.findAny().isEmpty })

            denyProbe = false
            adapter.start(DesktopMasqueLifecycleFixture.PROFILE_JSON, MasqueTransport.H2)
            assertEquals(2, launches)
            assertTrue(second.isAlive)
            assertTrue(adapter.isReady())
        } finally {
            adapter.stop()
        }
        assertFalse(second.isAlive)
        assertTrue(Files.list(privateRoot()).use { it.findAny().isEmpty })
    }
}
