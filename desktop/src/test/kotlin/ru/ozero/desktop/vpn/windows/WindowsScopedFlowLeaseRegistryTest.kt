package ru.ozero.desktop.vpn.windows

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class WindowsScopedFlowLeaseRegistryTest {
    @Test
    fun `prepared failed installation retains its tuple until cleanup succeeds`() {
        val events = mutableListOf<String>()
        val resource = FakeResource("prepared", events, listOf(IllegalStateException("close failed")))
        val failure = IllegalStateException("install failed")
        val registry = WindowsScopedFlowLeaseRegistry<String, FakeResource>(
            resourceFactory = { resource },
            installResource = { _, _ ->
                events += "install"
                throw failure
            },
            pendingCleanupFailureMessage = "pending cleanup",
        )
        val prepared = registry.prepare("tuple")
        assertSame(failure, assertThrows(IllegalStateException::class.java) { prepared.install() })
        assertThrows(IllegalStateException::class.java) { prepared.install() }
        assertThrows(IllegalStateException::class.java) { prepared.close() }
        assertThrows(IllegalStateException::class.java) { registry.prepare("tuple") }
        assertThrows(IllegalStateException::class.java) { registry.requireNoLiveLeases() }
        prepared.close()
        prepared.close()
        assertEquals(listOf("install", "close.prepared.1", "close.prepared.2"), events)
        assertDoesNotThrow { registry.requireNoLiveLeases() }
    }

    @Test
    fun `prepared lease may close before installation and cannot install afterwards`() {
        val events = mutableListOf<String>()
        val registry = WindowsScopedFlowLeaseRegistry<String, FakeResource>(
            resourceFactory = { FakeResource("unused", events) },
            installResource = { _, _ -> events += "install" },
            pendingCleanupFailureMessage = "pending cleanup",
        )
        val prepared = registry.prepare("tuple")
        prepared.close()
        assertThrows(IllegalStateException::class.java) { prepared.install() }
        assertEquals(listOf("close.unused.1"), events)
        assertDoesNotThrow { registry.requireNoLiveLeases() }
    }

    @Test
    fun `partial flow install cleanup is retried before another lease is installed`() {
        val events = mutableListOf<String>()
        val firstResource = FakeResource(
            "partial",
            events,
            listOf(IllegalStateException("close failed"), IllegalStateException("retry close failed")),
        )
        val secondResource = FakeResource("complete", events)
        var creations = 0
        val installFailure = IllegalArgumentException("second filter install failed")
        val registry = WindowsScopedFlowLeaseRegistry<String, FakeResource>(
            resourceFactory = {
                events += "resource.create"
                if (creations++ == 0) firstResource else secondResource
            },
            installResource = { resource, _ ->
                events += "install.${resource.id}"
                if (resource === firstResource) {
                    events += "install.partial-filter"
                    throw installFailure
                }
                events += "install.complete-filter"
            },
            pendingCleanupFailureMessage = "partial flow cleanup still pending",
        )

        val thrown = assertThrows(IllegalArgumentException::class.java) {
            registry.acquire("tuple-1")
        }
        assertSame(installFailure, thrown)
        assertEquals(1, thrown.suppressed.size)
        assertEquals("close failed", thrown.suppressed.single().message)

        val pendingFailure = assertThrows(WindowsEgressGuardException::class.java) {
            registry.acquire("tuple-2")
        }
        assertEquals("retry close failed", pendingFailure.cause?.message)
        assertEquals(5, events.size, "a pending partial install must block creation of another WFP lease")

        val lease = registry.acquire("tuple-2")
        assertEquals(
            listOf(
                "resource.create",
                "install.partial",
                "install.partial-filter",
                "close.partial.1",
                "close.partial.2",
                "close.partial.3",
                "resource.create",
                "install.complete",
                "install.complete-filter",
            ),
            events,
        )
        lease.close()
        assertEquals("close.complete.1", events.last())
    }

    @Test
    fun `failed per-flow close retains tuple and retries before idempotent release`() {
        val events = mutableListOf<String>()
        val resource = FakeResource("flow", events, listOf(IllegalStateException("engine close failed")))
        val replacementResource = FakeResource("replacement", events)
        var creations = 0
        val registry = WindowsScopedFlowLeaseRegistry<String, FakeResource>(
            resourceFactory = {
                events += "resource.create"
                if (creations++ == 0) resource else replacementResource
            },
            installResource = { _, flow -> events += "install.$flow" },
            pendingCleanupFailureMessage = "pending flow cleanup",
        )
        val lease = registry.acquire("tuple")

        assertThrows(IllegalStateException::class.java) { lease.close() }
        assertThrows(IllegalStateException::class.java) { registry.acquire("tuple") }
        assertThrows(IllegalStateException::class.java) { registry.requireNoLiveLeases() }

        lease.close()
        lease.close()
        assertEquals(listOf("resource.create", "install.tuple", "close.flow.1", "close.flow.2"), events)
        assertDoesNotThrow { registry.requireNoLiveLeases() }
        assertFalse(resource.isStillOpen())

        val replacement = registry.acquire("tuple")
        replacement.close()
        assertEquals("close.replacement.1", events.last())
    }

    private class FakeResource(
        val id: String,
        private val events: MutableList<String>,
        private val closeFailures: List<Throwable> = emptyList(),
    ) : AutoCloseable {
        private var closeAttempts = 0
        private var closed = false

        override fun close() {
            closeAttempts++
            events += "close.$id.$closeAttempts"
            closeFailures.getOrNull(closeAttempts - 1)?.let { throw it }
            closed = true
        }

        fun isStillOpen() = !closed
    }
}
