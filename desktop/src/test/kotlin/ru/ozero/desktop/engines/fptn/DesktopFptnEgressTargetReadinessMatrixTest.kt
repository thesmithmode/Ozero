package ru.ozero.desktop.engines.fptn

import java.util.concurrent.CompletableFuture
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.routing.RoutePlan

class DesktopFptnEgressTargetReadinessMatrixTest {
    @Test
    fun `readiness requires completed healthy startup process and interface`() {
        assertTrue(target().isReady())
        assertFalse(target(readiness = CompletableFuture()).isReady())
        assertFalse(target(exit = CompletableFuture.completedFuture(0)).isReady())

        val failedReadiness = CompletableFuture<Unit>().apply {
            completeExceptionally(IllegalStateException("startup failed"))
        }
        assertFalse(target(readiness = failedReadiness).isReady())
        assertFalse(target(processAlive = { false }).isReady())
        assertFalse(target(interfaceExists = { false }).isReady())
        assertFalse(target(processAlive = { error("process inspection failed") }).isReady())
        assertFalse(target(interfaceExists = { error("link inspection failed") }).isReady())
    }

    @Test
    fun `target constructor rejects noncanonical lease ids and out of range address sets`() {
        assertThrows(IllegalArgumentException::class.java) {
            target(parentLeaseId = "00000000-0000-0000-0000-00000000000A")
        }
        assertThrows(IllegalArgumentException::class.java) { target(addresses = emptyList()) }
        assertThrows(IllegalArgumentException::class.java) { target(addresses = listOf("10.0.0.2")) }
        assertThrows(IllegalArgumentException::class.java) { target(mtu = 575) }
        assertThrows(IllegalArgumentException::class.java) { target(upstreamHosts = emptyList()) }
        assertThrows(IllegalArgumentException::class.java) { target(upstreamHosts = listOf("proxy.example")) }
    }

    @Test
    fun `egress metadata accepts bounded address lists and rejects excess entries independently`() {
        val addresses = List(RoutePlan.MAX_PLAN_ENTRIES) { "10.0.0.$it/32" }
        val upstream = List(RoutePlan.MAX_PLAN_ENTRIES) { "192.0.2.$it" }
        assertTrue(target(addresses = addresses, upstreamHosts = upstream, mtu = RoutePlan.MAX_MTU).isReady())
        assertThrows(IllegalArgumentException::class.java) { target(addresses = addresses + "10.0.1.1/32") }
        assertThrows(IllegalArgumentException::class.java) { target(upstreamHosts = upstream + "198.51.100.1") }
        assertThrows(IllegalArgumentException::class.java) { target(mtu = RoutePlan.MAX_MTU + 1) }
        assertThrows(IllegalArgumentException::class.java) { target(parentLeaseId = LEASE_ID.dropLast(1)) }
        assertThrows(IllegalArgumentException::class.java) { target(parentLeaseId = "x".repeat(36)) }
    }

    private fun target(
        readiness: CompletableFuture<Unit> = CompletableFuture.completedFuture(Unit),
        exit: CompletableFuture<Int> = CompletableFuture(),
        processAlive: () -> Boolean = { true },
        interfaceExists: () -> Boolean = { true },
        parentLeaseId: String? = LEASE_ID,
        addresses: List<String> = listOf("10.7.0.2/32"),
        mtu: Int = 1420,
        upstreamHosts: List<String> = listOf("203.0.113.2"),
    ) = DesktopFptnEgressTarget(
        interfaceName = "ozero-fptn",
        addresses = addresses,
        mtu = mtu,
        upstreamHosts = upstreamHosts,
        parentHelperLeaseId = parentLeaseId,
        readiness = readiness,
        exit = exit,
        processAlive = processAlive,
        interfaceExists = interfaceExists,
    )

    private companion object {
        const val LEASE_ID = "00000000-0000-0000-0000-000000000001"
    }
}
