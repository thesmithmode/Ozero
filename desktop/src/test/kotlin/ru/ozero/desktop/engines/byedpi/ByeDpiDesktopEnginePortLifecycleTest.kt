package ru.ozero.desktop.engines.byedpi

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

internal class ByeDpiDesktopEnginePortLifecycleTest : ByeDpiEngineLifecycleFixture() {
    @Test
    fun `automatic port selection retries a bind race exactly once`() = withExecutable { executable ->
        val process = FakeManagedProcess(terminateResults = listOf(true))
        val allocated = ArrayDeque(listOf(24_101, 24_102))
        val engine = ByeDpiDesktopEngine.forTesting(
            executable = executable,
            processLauncher = ByeDpiProcessLauncher { _, _, _ -> process },
            availabilityProvider = { readyCapabilities() },
            portAllocator = { allocated.removeFirst() },
            isPortTaken = { it == 24_101 },
            readinessProbe = { true },
        )

        engine.start("{\"socksPort\":0}").use { session ->
            assertEquals(24_102, session.port)
        }
        assertEquals(0, allocated.size)
    }

    @Test
    fun `typed helper bind error retries on a fresh automatic port`() = withExecutable { executable ->
        var starts = 0
        val allocated = ArrayDeque(listOf(24_105, 24_106))
        val engine = ByeDpiDesktopEngine.forTesting(
            executable = executable,
            processLauncher = ByeDpiProcessLauncher { _, _, _ ->
                starts++
                if (starts == 1) {
                    throw ru.ozero.desktop.vpn.linux.LinuxHelperBrokerException(
                        "Порт ByeDPI уже занят", errorCode = "PORT_IN_USE",
                    )
                }
                FakeManagedProcess(terminateResults = listOf(true))
            },
            availabilityProvider = { readyCapabilities() },
            portAllocator = { allocated.removeFirst() },
            isPortTaken = { false },
            readinessProbe = { true },
        )
        engine.start("{\"socksPort\":0}").use { assertEquals(24_106, it.port) }
        assertEquals(2, starts)
    }

    @Test
    fun `automatic port retries when the exited child confirms the occupied listener`() = withExecutable { executable ->
        val first = FakeManagedProcess(terminateResults = listOf(true), bindCollision = true)
        first.exitUnexpectedly(1)
        val second = FakeManagedProcess(terminateResults = listOf(true))
        val allocated = ArrayDeque(listOf(24_110, 24_111))
        val children = ArrayDeque(listOf(first, second))
        var firstPortChecks = 0
        val engine = ByeDpiDesktopEngine.forTesting(
            executable = executable,
            processLauncher = ByeDpiProcessLauncher { _, _, _ -> children.removeFirst() },
            availabilityProvider = { readyCapabilities() },
            portAllocator = { allocated.removeFirst() },
            isPortTaken = { port -> port == 24_110 && ++firstPortChecks > 1 },
            readinessProbe = { true },
        )
        engine.start("{\"socksPort\":0}").use { session -> assertEquals(24_111, session.port) }
        assertEquals(1, first.terminateCalls)
        assertEquals(1, second.terminateCalls)
        assertEquals(0, allocated.size)
    }

    @Test
    fun `child bind error without a currently occupied port does not retry`() = withExecutable { executable ->
        val first = FakeManagedProcess(terminateResults = listOf(true), bindCollision = true)
        first.exitUnexpectedly(1)
        var starts = 0
        var allocations = 0
        val engine = ByeDpiDesktopEngine.forTesting(
            executable = executable,
            processLauncher = ByeDpiProcessLauncher { _, _, _ ->
                starts++
                first
            },
            availabilityProvider = { readyCapabilities() },
            portAllocator = {
                allocations++
                24_112
            },
            isPortTaken = { false },
            readinessProbe = { error("Exited child cannot be ready") },
        )
        assertThrows(IllegalStateException::class.java) { engine.start("{\"socksPort\":0}") }
        assertEquals(1, starts)
        assertEquals(1, allocations)
        assertEquals(1, first.terminateCalls)
    }

    @Test
    fun `fixed user port is never replaced after a confirmed child bind collision`() = withExecutable { executable ->
        val first = FakeManagedProcess(terminateResults = listOf(true), bindCollision = true)
        first.exitUnexpectedly(1)
        var starts = 0
        var checks = 0
        val engine = ByeDpiDesktopEngine.forTesting(
            executable = executable,
            processLauncher = ByeDpiProcessLauncher { _, _, _ ->
                starts++
                first
            },
            availabilityProvider = { readyCapabilities() },
            portAllocator = { error("Fixed ports must never allocate a replacement") },
            isPortTaken = { ++checks > 1 },
            readinessProbe = { error("Exited child cannot be ready") },
        )
        assertThrows(IllegalStateException::class.java) { engine.start("{\"socksPort\":24114}") }
        assertEquals(1, starts)
        assertEquals(2, checks)
        assertEquals(1, first.terminateCalls)
    }

    @Test
    fun `unresolved child cleanup never retries a reported bind failure`() = withExecutable { executable ->
        val first = FakeManagedProcess(terminateResults = listOf(false, true), bindCollision = true)
        first.exitUnexpectedly(1)
        var starts = 0
        val engine = ByeDpiDesktopEngine.forTesting(
            executable = executable,
            processLauncher = ByeDpiProcessLauncher { _, _, _ ->
                starts++
                first
            },
            availabilityProvider = { readyCapabilities() },
            portAllocator = { 24_113 },
            isPortTaken = { false },
            readinessProbe = { error("Exited child cannot be ready") },
        )
        assertThrows(IllegalStateException::class.java) { engine.start("{\"socksPort\":0}") }
        assertEquals(1, starts)
        assertEquals(1, first.terminateCalls)
        engine.stop()
        assertEquals(2, first.terminateCalls)
    }

    @Test
    fun `automatic port selection does not retry a failure when port is free`() = withExecutable { executable ->
        var launches = 0
        var allocated = 0
        val engine = ByeDpiDesktopEngine.forTesting(
            executable = executable,
            processLauncher = ByeDpiProcessLauncher { _, _, _ ->
                launches++
                throw IllegalStateException("ordinary failure")
            },
            availabilityProvider = { readyCapabilities() },
            portAllocator = {
                allocated++
                24_103
            },
            isPortTaken = { false },
            readinessProbe = { true },
        )
        assertThrows(IllegalStateException::class.java) { engine.start("{\"socksPort\":0}") }
        assertEquals(1, launches)
        assertEquals(1, allocated)
    }

    @Test
    fun `an unrelated early exit does not retry even if the port becomes occupied`() = withExecutable { executable ->
        val child = FakeManagedProcess(terminateResults = listOf(true))
        child.exitUnexpectedly(7)
        var allocations = 0
        var checks = 0
        val engine = ByeDpiDesktopEngine.forTesting(
            executable = executable,
            processLauncher = ByeDpiProcessLauncher { _, _, _ -> child },
            availabilityProvider = { readyCapabilities() },
            portAllocator = {
                allocations++
                24_104
            },
            isPortTaken = {
                checks++
                checks > 1
            },
            readinessProbe = { error("Exited process must not be probed") },
        )
        assertThrows(IllegalStateException::class.java) { engine.start("{\"socksPort\":0}") }
        assertEquals(1, allocations)
        assertEquals(1, child.terminateCalls)
    }
}
