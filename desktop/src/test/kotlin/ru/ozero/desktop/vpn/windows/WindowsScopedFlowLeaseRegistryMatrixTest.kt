package ru.ozero.desktop.vpn.windows

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class WindowsScopedFlowLeaseRegistryMatrixTest {
    @Test
    fun `validation runs before allocating a scoped resource`() {
        var allocations = 0
        val registry = registry(
            resourceFactory = {
                allocations++
                TrackingResource()
            },
        )
        val rejected = IllegalArgumentException("bad socket tuple")

        val failure = assertThrows(IllegalArgumentException::class.java) {
            registry.acquire("tuple") { throw rejected }
        }

        assertSame(rejected, failure)
        assertEquals(0, allocations)
        registry.requireNoLiveLeases()
    }

    @Test
    fun `duplicate live tuple is rejected and a lease closes its resource once`() {
        val resources = mutableListOf<TrackingResource>()
        val registry = registry(resourceFactory = { TrackingResource().also(resources::add) })
        val lease = registry.acquire("tuple")

        assertThrows(IllegalStateException::class.java) { registry.acquire("tuple") }
        assertEquals(1, resources.size)
        assertThrows(IllegalStateException::class.java) { registry.requireNoLiveLeases() }

        lease.close()
        lease.close()

        assertEquals(1, resources.single().closeCalls)
        registry.requireNoLiveLeases()
    }

    @Test
    fun `failed install closes its resource and preserves the installation exception`() {
        val resource = TrackingResource()
        val installFailure = IllegalStateException("filter add failed")
        val registry = registry(
            resourceFactory = { resource },
            install = { _, _ -> throw installFailure },
        )

        val failure = assertThrows(IllegalStateException::class.java) {
            registry.acquire("tuple")
        }

        assertSame(installFailure, failure)
        assertEquals(1, resource.closeCalls)
        registry.requireNoLiveLeases()
    }

    @Test
    fun `failed install cleanup is suppressed and retried before a later lease`() {
        var failFirstClose = true
        val pending = TrackingResource {
            if (failFirstClose) error("dynamic WFP session close failed")
        }
        val installed = TrackingResource()
        val resources = ArrayDeque(listOf(pending, installed))
        val installFailure = IllegalStateException("filter add failed")
        val registry = registry(
            resourceFactory = { resources.removeFirst() },
            install = { _, _ -> throw installFailure },
        )

        val failedInstall = assertThrows(IllegalStateException::class.java) {
            registry.acquire("first")
        }
        assertSame(installFailure, failedInstall)
        assertEquals(1, failedInstall.suppressed.size)
        assertEquals(1, pending.closeCalls)

        val pendingCleanupFailure = assertThrows(WindowsEgressGuardException::class.java) {
            registry.acquire("second")
        }
        assertEquals("failed to close a dynamic WFP session", pendingCleanupFailure.message)
        assertEquals(2, pending.closeCalls)
        assertEquals(0, installed.closeCalls)

        failFirstClose = false
        assertThrows(IllegalStateException::class.java) { registry.acquire("second") }
        assertEquals(3, pending.closeCalls)
        assertEquals(1, installed.closeCalls)
        registry.requireNoLiveLeases()
    }

    @Test
    fun `lease remains live after close failure and can be closed successfully on retry`() {
        var failFirstClose = true
        val resource = TrackingResource {
            if (failFirstClose) error("close failed")
        }
        val registry = registry(resourceFactory = { resource })
        val lease = registry.acquire("tuple")

        assertThrows(IllegalStateException::class.java) { lease.close() }
        assertEquals(1, resource.closeCalls)
        assertThrows(IllegalStateException::class.java) { registry.requireNoLiveLeases() }

        failFirstClose = false
        lease.close()
        lease.close()

        assertEquals(2, resource.closeCalls)
        registry.requireNoLiveLeases()
    }

    private fun registry(
        resourceFactory: () -> TrackingResource,
        install: (TrackingResource, String) -> Unit = { _, _ -> },
    ) = WindowsScopedFlowLeaseRegistry(
        resourceFactory = resourceFactory,
        installResource = install,
        pendingCleanupFailureMessage = "failed to close a dynamic WFP session",
    )

    private class TrackingResource(
        private val onClose: () -> Unit = {},
    ) : AutoCloseable {
        var closeCalls = 0
            private set

        override fun close() {
            closeCalls += 1
            onClose()
        }
    }
}
