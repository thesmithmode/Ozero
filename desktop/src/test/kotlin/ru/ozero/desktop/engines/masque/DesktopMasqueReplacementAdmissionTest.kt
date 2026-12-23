package ru.ozero.desktop.engines.masque

import java.nio.file.Files
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

internal class DesktopMasqueReplacementAdmissionTest : DesktopMasqueLifecycleFixture() {
    @Test
    fun `invalid replacement preserves the current verified process`() {
        val child = FakeProcess(forceAfter = 1)
        var launches = 0
        val adapter = adapter(runtime(child, ready = true, onLaunch = { launches++ }))
        try {
            adapter.start(DesktopMasqueLifecycleFixture.PROFILE_JSON, MasqueTransport.H2)
            assertTrue(adapter.isReady())

            assertThrows(IllegalArgumentException::class.java) {
                adapter.start("""{"private_key":"incomplete"}""", MasqueTransport.H3)
            }
            assertEquals(1, launches)
            assertTrue(child.isAlive)
            assertTrue(adapter.isReady())
        } finally {
            adapter.stop()
        }
        assertFalse(child.isAlive)
        assertTrue(Files.list(privateRoot()).use { it.findAny().isEmpty })
    }

    @Test
    fun `missing hook blocks replacement without stopping the current process`() {
        val child = FakeProcess(forceAfter = 1)
        var hookAvailable = true
        var launches = 0
        val runtime = DesktopMasqueRuntime(
            launch = { _, _, marker ->
                launches++
                publishTestMasqueReady(marker)
                child
            },
            allocateLoopbackPort = { 43_124 },
            nanoTime = { 0L },
            sleep = { error("Unexpected readiness delay") },
            readinessProbe = { true },
            readyHookAvailable = { hookAvailable },
        )
        val adapter = adapter(runtime)
        try {
            adapter.start(DesktopMasqueLifecycleFixture.PROFILE_JSON, MasqueTransport.H2)
            hookAvailable = false
            val failure = assertThrows(MasqueException::class.java) {
                adapter.start(DesktopMasqueLifecycleFixture.PROFILE_JSON, MasqueTransport.H3)
            }
            assertEquals("MASQUE readiness hook is missing or not executable", failure.message)
            assertEquals(1, launches)
            assertTrue(child.isAlive)
            assertTrue(adapter.isReady())
        } finally {
            adapter.stop()
        }
    }

    @Test
    fun `replacement waits for failed cleanup to release ownership`() {
        val first = FakeProcess(forceAfter = 4)
        val second = FakeProcess(forceAfter = 1)
        var launches = 0
        val runtime = DesktopMasqueRuntime(
            launch = { _, _, marker ->
                publishTestMasqueReady(marker)
                if (launches++ == 0) first else second
            },
            allocateLoopbackPort = { 43_124 },
            nanoTime = { 0L },
            sleep = { error("Unexpected readiness delay") },
            readinessProbe = { true },
        )
        val adapter = adapter(runtime)
        try {
            adapter.start(DesktopMasqueLifecycleFixture.PROFILE_JSON, MasqueTransport.H2)
            assertThrows(MasqueException::class.java) {
                adapter.start(DesktopMasqueLifecycleFixture.PROFILE_JSON, MasqueTransport.H3)
            }
            assertEquals(1, launches)
            assertTrue(first.isAlive)
            assertFalse(adapter.isReady())
            adapter.start(DesktopMasqueLifecycleFixture.PROFILE_JSON, MasqueTransport.H3)
            assertFalse(first.isAlive)
            assertTrue(second.isAlive)
            assertEquals(2, launches)
            assertTrue(adapter.isReady())
        } finally {
            adapter.stop()
        }
        assertFalse(second.isAlive)
        assertTrue(Files.list(privateRoot()).use { it.findAny().isEmpty })
    }
}
