package ru.ozero.desktop.engines.fptn

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.routing.RoutePlan
import java.util.concurrent.CompletableFuture

class DesktopFptnEgressTargetTest {
    @Test
    fun `target exposes FPTN interface and exact upstream endpoints`() {
        val target = target()

        assertEquals("ozero-fptn", target.interfaceName)
        assertEquals(listOf("10.7.0.2/32", "fd00::2/128"), target.addresses)
        assertEquals(1420, target.mtu)
        assertEquals(listOf("203.0.113.2", "2001:db8::8"), target.upstreamHosts)
        assertEquals(HELPER_LEASE_ID, target.parentHelperLeaseId)
        assertTrue(target.readiness.isDone)
        assertTrue(target.isReady())
    }

    @Test
    fun `target stops being ready after runner exit or interface loss`() {
        val exit = CompletableFuture<Int>()
        val target = DesktopFptnEgressTarget.create(
            plan(), { true }, exit, { true }, HELPER_LEASE_ID, isWindows = false,
        )
        exit.complete(0)
        assertFalse(target.isReady())

        var interfaceAvailable = true
        val interfaceTarget = DesktopFptnEgressTarget.create(
            plan(),
            { true },
            CompletableFuture(),
            { interfaceAvailable },
            HELPER_LEASE_ID,
            isWindows = false,
        )
        interfaceAvailable = false
        assertFalse(interfaceTarget.isReady())
    }

    @Test
    fun `target rejects incomplete or malformed egress data`() {
        val exit = CompletableFuture<Int>()
        assertThrows(IllegalArgumentException::class.java) {
            DesktopFptnEgressTarget(
                interfaceName = "other0",
                addresses = listOf("10.7.0.2/32"),
                mtu = 1420,
                upstreamHosts = listOf("203.0.113.2"),
                parentHelperLeaseId = HELPER_LEASE_ID,
                readiness = CompletableFuture.completedFuture(Unit),
                exit = exit,
                processAlive = { true },
                interfaceExists = { true },
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            DesktopFptnEgressTarget.create(
                plan().copy(addresses = emptyList()), { true }, exit, { true }, HELPER_LEASE_ID, false,
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            DesktopFptnEgressTarget.create(plan().copy(mtu = 100), { true }, exit, { true }, HELPER_LEASE_ID, false)
        }
        assertThrows(IllegalArgumentException::class.java) {
            DesktopFptnEgressTarget.create(
                plan().copy(bypassRoutes = emptyList()), { true }, exit, { true }, HELPER_LEASE_ID, false,
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            DesktopFptnEgressTarget.create(
                plan().copy(bypassRoutes = listOf("203.0.113.0/24")), { true }, exit, { true }, HELPER_LEASE_ID, false,
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            DesktopFptnEgressTarget.create(plan(), { true }, exit, { true }, null, isWindows = false)
        }
        val windowsTarget = DesktopFptnEgressTarget.create(
            plan(), { true }, exit, { true }, null, isWindows = true,
        )
        assertNull(windowsTarget.parentHelperLeaseId)
    }

    @Test
    fun `egress publication rejects a different adapter or a runner lost before readiness`() {
        fun create(routes: RoutePlan, exit: CompletableFuture<Int>) = DesktopFptnEgressTarget.create(
            routes, { true }, exit, { true }, HELPER_LEASE_ID, isWindows = false,
        )
        val wrongAdapter = plan().copy(interfaceName = "ozero-other")
        assertThrows(IllegalArgumentException::class.java) { create(wrongAdapter, CompletableFuture()) }
        assertThrows(IllegalArgumentException::class.java) { create(plan(), CompletableFuture.completedFuture(1)) }
    }

    @Test
    fun `a broad bypass route invalidates the whole egress lease in either order`() {
        val endpoint = "203.0.113.2/32"
        val subnet = "203.0.113.0/24"
        for (routes in listOf(listOf(endpoint, subnet), listOf(subnet, endpoint))) {
            val planFailure = assertThrows(IllegalArgumentException::class.java) {
                plan().copy(bypassRoutes = routes)
            }
            assertEquals(
                "Upstream bypass routes must be exact endpoint host routes (/32 or /128)",
                planFailure.message,
            )

            // A caller can retain and mutate the list after RoutePlan validates it.
            val mutableRoutes = mutableListOf(endpoint)
            val validatedPlan = plan().copy(bypassRoutes = mutableRoutes)
            mutableRoutes.clear()
            mutableRoutes.addAll(routes)
            val targetFailure = assertThrows(IllegalArgumentException::class.java) {
                DesktopFptnEgressTarget.create(
                    validatedPlan, { true }, CompletableFuture(), { true }, HELPER_LEASE_ID, false,
                )
            }
            assertEquals("FPTN upstream routes must be exact endpoint host routes", targetFailure.message)
        }
    }

    private fun target(): DesktopFptnEgressTarget = DesktopFptnEgressTarget.create(
        plan(),
        { true },
        CompletableFuture(),
        { true },
        HELPER_LEASE_ID,
        isWindows = false,
    )

    private fun plan(): RoutePlan = RoutePlan(
        interfaceName = "ozero-fptn",
        addresses = listOf("10.7.0.2/32", "fd00::2/128"),
        mtu = 1420,
        fwmark = null,
        tunnelRoutes = listOf("0.0.0.0/1", "128.0.0.0/1"),
        bypassRoutes = listOf("203.0.113.2/32", "203.0.113.2/32", "2001:db8::8/128"),
    )

    companion object {
        private const val HELPER_LEASE_ID = "00000000-0000-0000-0000-000000000001"
    }
}
