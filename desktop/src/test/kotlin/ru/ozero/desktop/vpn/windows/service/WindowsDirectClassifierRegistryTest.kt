package ru.ozero.desktop.vpn.windows.service

import java.io.IOException
import java.nio.file.Path
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WindowsDirectClassifierRegistryTest {
    private val owner = WindowsPipeCaller("S-1-5-21-100", 1, 123, true)
    private val id = UUID.randomUUID()
    private val executable = Path.of("/protected/sing-box.exe").toAbsolutePath().normalize()

    @Test
    fun `owner and registered classifier control one retryable runtime`() {
        var alive = true
        var removed = 0
        val facts = WindowsDirectProcessFacts(123, Instant.parse("2026-01-01T00:00:00Z"), executable)
        val identity = WindowsDirectClassifierIdentity(
            inspect = { facts },
            isPinnedImage = { true },
            ownsPair = { ui, uiPid, child, childPid -> ui == 111 && uiPid == 123L && child == 222 && childPid == 333L },
            hold = { _, _, _ ->
                object : WindowsDirectProcessGuard {
                    override fun hasExited() = !alive
                    override fun terminate() {
                        alive = false
                    }
                    override fun close() = Unit
                }
            },
        )
        val registry = WindowsDirectClassifierRegistry(
            stage = { _, _ -> WindowsStagedClassifierRuntime(executable, executable.parent) { removed++ } },
            register = identity::register,
            runtimeInUse = { false },
        )
        registry.prepare(owner, id)
        awaitState(registry, WindowsDirectClassifierState.READY)
        assertThrows(IllegalArgumentException::class.java) { registry.state(owner.copy(processId = 124), id) }
        registry.register(owner, id, 333)
        awaitState(registry, WindowsDirectClassifierState.REGISTERED)
        assertTrue(registry.authorize(owner, id, 111, 222, null))
        assertFalse(registry.authorize(owner, id, 111, 223, null))
        assertThrows(IllegalStateException::class.java) { registry.close(owner, id) }
        assertThrows(IllegalStateException::class.java) { registry.state(owner, id) }
        assertEquals(0, removed)
        alive = false
        registry.close(owner, id)
        registry.close(owner, id)
        assertEquals(1, removed)
    }

    @Test
    fun `failed staging keeps partial cleanup until retry`() {
        var cleanupAttempts = 0
        val diagnostics = mutableListOf<Pair<String, Throwable>>()
        val registry = WindowsDirectClassifierRegistry(
            recordFailure = { category, failure ->
                diagnostics += category to failure
                error("journal unavailable")
            },
            stage = { _, _ ->
                throw WindowsDirectRuntimeStartFailure(
                    AutoCloseable {
                        cleanupAttempts++
                        if (cleanupAttempts == 1) throw IOException("locked")
                    },
                    IOException("staging failed"),
                )
            },
            register = { _, _, _ -> error("registration must not run") },
            runtimeInUse = { false },
        )
        registry.prepare(owner, id)
        awaitState(registry, WindowsDirectClassifierState.FAILED)
        val (category, failure) = diagnostics.single()
        assertEquals("CLASSIFIER_STAGE", category)
        assertEquals(category, failure.message)
        assertEquals(null, failure.cause)
        assertTrue(failure.stackTrace.any { it.fileName == "WindowsDirectClassifierRegistryTest.kt" })
        assertFalse(failure.stackTraceToString().contains("staging failed"))
        assertThrows(IOException::class.java) { registry.disconnect(owner) }
        assertThrows(IllegalStateException::class.java) { registry.prepare(owner, UUID.randomUUID()) }
        registry.disconnect(owner)
        assertEquals(2, cleanupAttempts)
    }

    @Test
    fun `disconnect terminates only the registered child before deleting its runtime`() {
        var alive = true
        var terminated = 0
        var removed = 0
        val facts = WindowsDirectProcessFacts(123, Instant.parse("2026-01-01T00:00:00Z"), executable)
        val identity = WindowsDirectClassifierIdentity(
            inspect = { facts },
            isPinnedImage = { true },
            hold = { _, pid, _ ->
                assertEquals(333L, pid)
                object : WindowsDirectProcessGuard {
                    override fun hasExited() = !alive
                    override fun terminate() {
                        terminated++
                        alive = false
                    }
                    override fun close() = Unit
                }
            },
        )
        val registry = WindowsDirectClassifierRegistry(
            stage = { _, _ -> WindowsStagedClassifierRuntime(executable, executable.parent) { removed++ } },
            register = identity::register,
            runtimeInUse = { alive },
        )
        registry.prepare(owner, id)
        awaitState(registry, WindowsDirectClassifierState.READY)
        registry.register(owner, id, 333)
        awaitState(registry, WindowsDirectClassifierState.REGISTERED)
        registry.disconnect(owner.copy(processId = 124))
        assertEquals(0, terminated)
        registry.disconnect(owner)
        assertEquals(1, terminated)
        assertEquals(1, removed)
    }

    @Test
    fun `failed registration retains handle cleanup without terminating an unverified process`() {
        var closes = 0
        var removed = 0
        val retained = AutoCloseable {
            closes++
            if (closes == 1) throw IOException("handle close failed")
        }
        var diagnostic: String? = null
        val registry = WindowsDirectClassifierRegistry(
            recordFailure = { category, _ -> diagnostic = category },
            stage = { _, _ -> WindowsStagedClassifierRuntime(executable, executable.parent) { removed++ } },
            register = { _, _, _ -> throw WindowsDirectProcessCleanupFailure(retained, IOException("invalid image")) },
            runtimeInUse = { false },
        )
        registry.prepare(owner, id)
        awaitState(registry, WindowsDirectClassifierState.READY)
        registry.register(owner, id, 333)
        awaitState(registry, WindowsDirectClassifierState.FAILED)
        assertEquals("CLASSIFIER_REGISTER", diagnostic)
        assertThrows(IOException::class.java) { registry.disconnect(owner) }
        assertEquals(0, removed)
        registry.disconnect(owner)
        assertEquals(2, closes)
        assertEquals(1, removed)
    }

    @Test
    fun `disconnect during staging never publishes a usable runtime`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        var removed = 0
        val registry = WindowsDirectClassifierRegistry(
            stage = { _, _ ->
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                WindowsStagedClassifierRuntime(executable, executable.parent) { removed++ }
            },
            register = { _, _, _ -> error("registration must not run") },
            runtimeInUse = { false },
        )
        val executor = Executors.newSingleThreadExecutor()
        try {
            registry.prepare(owner, id)
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val closing = executor.submit { registry.disconnect(owner) }
            release.countDown()
            closing.get(5, TimeUnit.SECONDS)
            assertEquals(1, removed)
            assertThrows(IllegalStateException::class.java) { registry.state(owner, id) }
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    private fun awaitState(registry: WindowsDirectClassifierRegistry, expected: WindowsDirectClassifierState) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < deadline && registry.state(owner, id) != expected) Thread.sleep(5)
        assertEquals(expected, registry.state(owner, id))
    }
}
