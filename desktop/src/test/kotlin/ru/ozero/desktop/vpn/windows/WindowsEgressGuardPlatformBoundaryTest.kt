package ru.ozero.desktop.vpn.windows

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.api.parallel.Resources

class WindowsEgressGuardPlatformBoundaryTest {
    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    fun `invalid bridge identities fail before global semaphore or native guard acquisition`() {
        // Resolve JNA for the host before changing the platform reported to the guard.
        val guard = WindowsEgressGuard
        val original = System.getProperty("os.name")
        val invalid = listOf((1..17).toList(), listOf(1, 1), listOf(2, 0), listOf(-1), listOf(2, 7))
        try {
            System.setProperty("os.name", "Windows 11")
            for (interfaces in invalid) {
                val failure = assertThrows(IllegalArgumentException::class.java) {
                    guard.acquire(
                        tunnelInterfaceIndex = 7,
                        bypassEndpoints = listOf(WindowsEgressGuard.BypassEndpoint("8.8.8.8", 2, true)),
                        ownedRoutes = emptyList(),
                        permittedEgressInterfaceIndices = interfaces,
                        recoverRoute = { error("No recovery should run") },
                    )
                }
                assertEquals("Windows bridge egress interface list is invalid", failure.message)
            }
        } finally {
            if (original == null) System.clearProperty("os.name") else System.setProperty("os.name", original)
        }
    }

    @Test
    fun `native guard entry points reject unsupported operating systems before loading WFP`() {
        assumeFalse(System.getProperty("os.name").startsWith("Windows", ignoreCase = true))

        val acquireFailure = assertThrows(IllegalArgumentException::class.java) {
            WindowsEgressGuard.acquire(
                tunnelInterfaceIndex = 7,
                bypassEndpoints = listOf(
                    WindowsEgressGuard.BypassEndpoint("8.8.8.8", 2, hardwareInterface = true),
                ),
                ownedRoutes = emptyList(),
                recoverRoute = {},
            )
        }
        assertEquals("Windows egress guard can only run on Windows", acquireFailure.message)

        val recoveryFailure = assertThrows(IllegalArgumentException::class.java) {
            WindowsEgressGuard.recoverOrphanedLease(recoverRoute = {})
        }
        assertEquals("Windows egress guard can only recover on Windows", recoveryFailure.message)
    }

    @Test
    fun `socket permits and underlay interface access fail closed without an active lease`() {
        val underlayFailure = assertThrows(WindowsEgressGuardException::class.java) {
            WindowsEgressGuard.permitUnderlayFlow(
                WindowsEgressGuard.UnderlayFlow(
                    interfaceIndex = 2,
                    localAddress = "192.168.1.10",
                    localPort = 51_234,
                    remoteAddress = "149.154.175.50",
                    remotePort = 443,
                ),
            )
        }
        assertEquals("A Windows underlay flow requires an active egress guard", underlayFailure.message)

        val warpFailure = assertThrows(WindowsEgressGuardException::class.java) {
            WindowsEgressGuard.permitWarpTelegramFlow(
                WindowsEgressGuard.WarpTelegramFlow(
                    interfaceName = "warp0",
                    interfaceIndex = 3,
                    localAddress = "10.0.0.2",
                    localPort = 51_234,
                    remoteAddress = "149.154.175.50",
                    remotePort = 443,
                ),
            )
        }
        assertEquals("A WARP scoped flow requires an active egress guard", warpFailure.message)

        val interfaceFailure = assertThrows(WindowsEgressGuardException::class.java) {
            WindowsEgressGuard.underlayInterfaceIndex()
        }
        assertEquals("A Windows underlay flow requires an active egress guard", interfaceFailure.message)
    }

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    fun `differential test filters reject non global or non IPv4 destinations before installation`() {
        assumeFalse(System.getProperty("os.name").startsWith("Windows", ignoreCase = true))
        // Resolve JNA for the host before changing the platform reported to the guard.
        val guard = WindowsEgressGuard
        val original = System.getProperty("os.name")
        try {
            System.setProperty("os.name", "Windows 11")
            for (address in listOf("127.0.0.1", "192.0.2.1", "2606:4700:4700:0:0:0:0:1111")) {
                assertThrows(IllegalArgumentException::class.java) {
                    WindowsWfpTestSupport.installDifferentialBlockForTest(address)
                }
            }
            assertThrows(IllegalArgumentException::class.java) {
                WindowsWfpTestSupport.permitUnderlayFlowForTest(
                    WindowsEgressGuard.UnderlayFlow(2, "192.168.1.10", 12345, "192.0.2.1", 443),
                )
            }.also { assertEquals("Underlay flow remote address must be globally routable", it.message) }
        } finally {
            if (original == null) System.clearProperty("os.name") else System.setProperty("os.name", original)
        }
    }
}
