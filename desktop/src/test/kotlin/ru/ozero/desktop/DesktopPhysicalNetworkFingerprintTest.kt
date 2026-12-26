package ru.ozero.desktop

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DesktopPhysicalNetworkFingerprintTest {
    @Test
    fun `linux route fingerprint keeps physical gateways and ignores ozero default routes`() {
        val routes = DesktopPhysicalNetworkFingerprint.parseLinuxDefaultRoutes(
            """
            [
              {"dst":"default","dev":"wlan0","gateway":"192.0.2.1","metric":100,"table":"main"},
              {"dst":"default","dev":"ozero-warp0","gateway":"10.64.0.1","metric":0,"table":"main"},
              {"dst":"10.0.0.0/8","dev":"eth0","gateway":"192.0.2.2"}
            ]
            """.trimIndent(),
            "-4",
        )

        assertEquals(listOf("linux:-4:main:wlan0:192.0.2.1:100"), routes)
    }

    @Test
    fun `windows route fingerprint ignores virtual tunnel and keeps hardware gateway`() {
        val routes = DesktopPhysicalNetworkFingerprint.parseWindowsDefaultRoutes(
            """
            [
              {"addressFamily":"IPv4","interfaceIndex":8,"interfaceAlias":"Wi-Fi","nextHop":"192.0.2.1","routeMetric":20,"hardwareInterface":true},
              {"addressFamily":"IPv4","interfaceIndex":55,"interfaceAlias":"ozero WARP","nextHop":"10.64.0.1","routeMetric":1,"hardwareInterface":false}
            ]
            """.trimIndent(),
        )

        assertEquals(listOf("windows:IPv4:8:Wi-Fi:192.0.2.1:20"), routes)
    }

    @Test
    fun `owned tunnel names are excluded independently of their addresses`() {
        listOf("ozero-warp", "ozero-sbox", "ozero-urnet", "OZERO TUN").forEach {
            assertTrue(DesktopPhysicalNetworkFingerprint.isOzeroInterface(it))
        }
        assertFalse(DesktopPhysicalNetworkFingerprint.isOzeroInterface("wlan0"))
    }

    @Test
    fun `guard ignores unchanged heartbeats and invalidates only a changed physical fingerprint`() {
        val guard = DesktopWarpPhysicalNetworkGuard()
        val baseline = listOf("eth0:192.0.2.10", "default:192.0.2.1")

        assertFalse(guard.sessionChanged(7, baseline))
        assertFalse(guard.networkChanged(7, baseline))
        assertTrue(guard.networkChanged(7, listOf("eth0:192.0.2.11", "default:192.0.2.1")))
        assertFalse(guard.networkChanged(6, listOf("changed")))
    }

    @Test
    fun `new session resets baseline and missing evidence requires verification`() {
        val guard = DesktopWarpPhysicalNetworkGuard()

        assertFalse(guard.sessionChanged(4, listOf("eth0:192.0.2.10", "gateway:192.0.2.1")))
        assertFalse(guard.sessionChanged(null, null))
        assertFalse(guard.sessionChanged(5, listOf("eth0:198.51.100.10", "gateway:198.51.100.1")))
        assertFalse(guard.networkChanged(4, listOf("old generation")))
        assertTrue(guard.sessionChanged(6, null))
        assertTrue(guard.networkChanged(6, listOf("now available")))
    }

    @Test
    fun `address-only change invalidates the current session and a new session starts with a fresh baseline`() =
        runBlocking {
            var generation: Long? = 7
            var physical = listOf("link:wlan0:192.0.2.10", "default:wlan0:192.0.2.1")
            val invalidated = mutableListOf<Long>()
            val observer = DesktopWarpNetworkObserver(
                activeGeneration = { generation },
                markChanged = { invalidated.add(it) },
                fingerprint = { physical },
            )
            observer.observeSession(generation)
            observer.recheck() // An unchanged network event.
            assertTrue(invalidated.isEmpty())
            physical = listOf("link:wlan0:192.0.2.11", "default:wlan0:192.0.2.1")
            observer.recheck() // A wake or route event uses the same check.
            assertEquals(listOf(7L), invalidated)
            generation = 8
            observer.observeSession(generation)
            observer.recheck()
            assertEquals(listOf(7L), invalidated)
        }
}
