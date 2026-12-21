package ru.ozero.desktop.vpn.routing

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class WindowsRouteConfiguratorServiceRecoveryTest {
    @Test
    fun `service recovery restores orphan guard before replaying the DNS journal`() {
        val events = mutableListOf<String>()
        val backend = RecoveryBackend()
        val journal = recoveryJournal(events)
        val configurator = WindowsRouteConfigurator(
            isWindows = { true },
            backendFactory = {
                events += "backend-open"
                backend
            },
            recoverOrphanedGuard = { supplied ->
                assertSame(backend, supplied)
                events += "guard-recovery"
            },
            dnsRecoveryJournal = journal,
        )

        configurator.recoverServiceNetworkState()

        assertEquals(listOf("backend-open", "guard-recovery", "dns-recovery"), events)
    }

    @Test
    fun `failed guard recovery prevents DNS mutation from starting`() {
        val events = mutableListOf<String>()
        val guardFailure = IllegalStateException("guard recovery remains incomplete")
        val configurator = WindowsRouteConfigurator(
            isWindows = { true },
            backendFactory = {
                events += "backend-open"
                RecoveryBackend()
            },
            recoverOrphanedGuard = {
                events += "guard-recovery"
                throw guardFailure
            },
            dnsRecoveryJournal = recoveryJournal(events),
        )

        val failure = assertThrows(IllegalStateException::class.java) {
            configurator.recoverServiceNetworkState()
        }

        assertSame(guardFailure, failure)
        assertEquals(listOf("backend-open", "guard-recovery"), events)
        assertFalse("dns-recovery" in events)
    }

    @Test
    fun `non-Windows service recovery fails before opening its backend`() {
        var backendOpened = false
        var guardRecoveryCalled = false
        var dnsRecoveryCalled = false
        val configurator = WindowsRouteConfigurator(
            isWindows = { false },
            backendFactory = {
                backendOpened = true
                RecoveryBackend()
            },
            recoverOrphanedGuard = { guardRecoveryCalled = true },
            dnsRecoveryJournal = object : WindowsDnsRecoveryJournal {
                override fun recordBeforeMutation(interfaceIndex: Int, snapshot: WindowsDnsSnapshot) = Unit
                override fun clearAfterRestore(interfaceIndex: Int) = Unit
                override fun recover(backend: WindowsDnsBackend) {
                    dnsRecoveryCalled = true
                }
            },
        )

        assertThrows(IllegalArgumentException::class.java) { configurator.recoverServiceNetworkState() }

        assertFalse(backendOpened)
        assertFalse(guardRecoveryCalled)
        assertFalse(dnsRecoveryCalled)
    }

    private fun recoveryJournal(events: MutableList<String>) = object : WindowsDnsRecoveryJournal {
        override fun recordBeforeMutation(interfaceIndex: Int, snapshot: WindowsDnsSnapshot) = Unit
        override fun clearAfterRestore(interfaceIndex: Int) = Unit
        override fun recover(backend: WindowsDnsBackend) {
            events += "dns-recovery"
        }
    }

    private class RecoveryBackend : WindowsRouteBackend {
        override fun owner(interfaceIndex: Int, expectedName: String) =
            ru.ozero.desktop.vpn.routing.WindowsDnsOwner(
                interfaceIndex,
                "00000000-0000-0000-0000-000000000001",
                expectedName,
            )

        override fun findRoute(interfaceName: String, address: String): UpstreamRoute = error("not used")
        override fun findBridgeAdapter(interfaceName: String): String = error("not used")
        override fun existingRoutes(prefix: String): List<RouteEntry> = error("not used")
        override fun addRoute(entry: RouteEntry) = error("not used")
        override fun removeRoute(entry: RouteEntry) = error("not used")
        override fun snapshot(interfaceIndex: Int) = error("not used")
        override fun set(interfaceIndex: Int, ipv4: List<String>, ipv6: List<String>) = error("not used")
    }
}
