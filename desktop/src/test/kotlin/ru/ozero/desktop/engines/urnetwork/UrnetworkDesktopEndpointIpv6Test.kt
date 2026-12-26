package ru.ozero.desktop.engines.urnetwork

import java.io.IOException
import java.util.concurrent.CancellationException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class UrnetworkDesktopEndpointIpv6Test {
    @Test
    fun `disabled IPv6 retains only IPv4 routes and ignores optional IPv6-only hosts`() {
        val endpoints = UrnetworkDesktopHostAdapter.resolveControlPlaneEndpoints(ipv6Enabled = false) { host ->
            when (host) {
                "api.bringyour.com" -> listOf("2001:db8::1", "198.51.100.1", "198.51.100.1")
                "connect.bringyour.com" -> listOf("198.51.100.2", "2001:db8::2")
                "api-v6.ur.network" -> listOf("2001:db8::3")
                else -> emptyList()
            }
        }
        val metadata = UrnetworkDesktopHostAdapter.createEgressMetadata("ozero-urnet", endpoints)
        assertEquals(listOf("198.51.100.1/32", "198.51.100.2/32"), metadata.bypassRoutes)
        assertFalse(endpoints.any { it.hostname == "api-v6.ur.network" })
        assertEquals(2, endpoints.size)
    }

    @Test
    fun `enabled IPv6 retains both families and IPv6-only endpoints`() {
        val endpoints = UrnetworkDesktopHostAdapter.resolveControlPlaneEndpoints(ipv6Enabled = true) { host ->
            when (host) {
                "api.bringyour.com" -> listOf("198.51.100.1", "2001:db8::1")
                "connect.bringyour.com" -> listOf("2001:db8::2")
                "api-v6.ur.network" -> listOf("2001:db8::3")
                else -> emptyList()
            }
        }
        val metadata = UrnetworkDesktopHostAdapter.createEgressMetadata("ozero-urnet", endpoints)
        assertTrue("198.51.100.1/32" in metadata.bypassRoutes)
        assertEquals(4, metadata.bypassRoutes.size)
        assertTrue(endpoints.any { it.hostname == "api-v6.ur.network" })
        assertTrue(metadata.bypassRoutes.any { it.endsWith("/128") })
    }

    @Test
    fun `alternate endpoint uses only protected addresses in enabled families`() {
        for (ipv6Enabled in listOf(false, true)) {
            val endpoints = UrnetworkDesktopHostAdapter.resolveControlPlaneEndpoints(ipv6Enabled) { host ->
                when (host) {
                    "api.bringyour.com", "connect.bringyour.com" -> listOf("198.51.100.1")
                    "alt.bringyour.com" -> listOf("198.51.100.2", "2001:0db8:0:0:0:0:0:2")
                    else -> emptyList()
                }
            }
            val pins = org.json.JSONObject(UrnetworkDesktopHostAdapter.controlPlanePinsJson(endpoints))
            val alt = pins.getJSONArray("alt.bringyour.com")
            val addresses = (0 until alt.length()).map(alt::getString).toSet()
            assertEquals(
                if (ipv6Enabled) setOf("198.51.100.2", "2001:db8::2") else setOf("198.51.100.2"),
                addresses,
            )
            val routes = UrnetworkDesktopHostAdapter.createEgressMetadata("ozero-urnet", endpoints).bypassRoutes
            assertTrue("198.51.100.2/32" in routes)
            assertEquals(ipv6Enabled, "2001:db8::2/128" in routes)
        }
    }

    @Test
    fun `each required host needs IPv4 when IPv6 is disabled`() {
        for (missingIpv4 in listOf("api.bringyour.com", "connect.bringyour.com")) {
            assertThrows(IllegalStateException::class.java) {
                UrnetworkDesktopHostAdapter.resolveControlPlaneEndpoints(ipv6Enabled = false) { host ->
                    when (host) {
                        missingIpv4 -> listOf("2001:db8::1")
                        "api.bringyour.com", "connect.bringyour.com" -> listOf("198.51.100.1")
                        else -> emptyList()
                    }
                }
            }
        }
    }

    @Test
    fun `interruption while resolving an optional endpoint aborts startup`() {
        val visited = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        try {
            assertThrows(InterruptedException::class.java) {
                UrnetworkDesktopHostAdapter.resolveControlPlaneEndpoints(ipv6Enabled = false) { host ->
                    visited += host
                    if (host == "api.ur.network") throw InterruptedException("cancelled")
                    listOf("198.51.100.1")
                }
            }
            assertTrue(Thread.currentThread().isInterrupted)
            assertTrue("api.ur.network" in visited)
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun `optional DNS failure retains required endpoints`() {
        val endpoints = UrnetworkDesktopHostAdapter.resolveControlPlaneEndpoints(ipv6Enabled = false) { host ->
            when (host) {
                "api.bringyour.com", "connect.bringyour.com" -> listOf("198.51.100.1")
                else -> throw IOException("unavailable")
            }
        }
        assertEquals(setOf("api.bringyour.com", "connect.bringyour.com"), endpoints.map { it.hostname }.toSet())
    }

    @Test
    fun `cancellation while resolving an optional endpoint aborts startup`() {
        val visited = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        assertThrows(CancellationException::class.java) {
            UrnetworkDesktopHostAdapter.resolveControlPlaneEndpoints(ipv6Enabled = false) { host ->
                visited += host
                if (host == "api.ur.network") throw CancellationException("cancelled")
                listOf("198.51.100.1")
            }
        }
        assertTrue("api.ur.network" in visited)
    }
}
