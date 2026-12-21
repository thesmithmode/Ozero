package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DesktopVpnTakeoverDetectorTest {
    private val existing = DesktopVpnRouteOwner("tun0", "tun0")
    private val incoming = DesktopVpnRouteOwner("tun1", "tun1")

    @Test
    fun `existing VPN and transient changes do not disconnect`() {
        val detector = DesktopVpnTakeoverDetector()
        assertNull(detector.observe(setOf(existing)))
        assertNull(detector.observe(setOf(existing)))
        assertNull(detector.observe(setOf(existing, incoming)))
        assertNull(detector.observe(null))
        assertNull(detector.observe(setOf(existing, incoming)))
        assertNull(detector.observe(setOf(existing)))
        assertNull(detector.observe(setOf(existing, incoming)))
        assertEquals(incoming, detector.observe(setOf(existing, incoming)))
    }

    @Test
    fun `unavailable initial snapshot cannot establish a takeover`() {
        val detector = DesktopVpnTakeoverDetector()
        assertNull(detector.observe(null))
        assertNull(detector.observe(setOf(incoming)))
        assertNull(detector.observe(setOf(incoming)))
    }

    @Test
    fun `failed probe breaks confirmation without replacing the baseline`() {
        val detector = DesktopVpnTakeoverDetector()
        detector.observe(setOf(existing))
        detector.observe(setOf(existing, incoming))
        assertNull(detector.observe(null))
        assertNull(detector.observe(setOf(existing, incoming)))
        assertEquals(incoming, detector.observe(setOf(existing, incoming)))
    }

    @Test
    fun `different new owners cannot confirm each other`() {
        val detector = DesktopVpnTakeoverDetector()
        detector.observe(emptySet())
        assertNull(detector.observe(setOf(existing)))
        assertNull(detector.observe(setOf(incoming)))
        assertEquals(incoming, detector.observe(setOf(incoming)))
    }

    @Test
    fun `confirmation is requested only for a newly selected owner`() {
        val detector = DesktopVpnTakeoverDetector()
        assertFalse(detector.needsConfirmation)
        detector.observe(setOf(existing))
        assertFalse(detector.needsConfirmation)
        detector.observe(setOf(existing, incoming))
        assertTrue(detector.needsConfirmation)
        detector.observe(null)
        assertFalse(detector.needsConfirmation)
    }

    @Test
    fun `IPv6 default and split routes qualify independently of IPv4 routes`() {
        assertTrue(DesktopVpnRoutes.coversDefault(setOf("::/0")))
        assertTrue(DesktopVpnRoutes.coversDefault(setOf("::/1", "8000::/1")))
        assertFalse(DesktopVpnRoutes.coversDefault(setOf("::/1", "2001:db8::/32")))
    }

    @Test
    fun `only default and paired split routes cover the internet`() {
        assertTrue(DesktopVpnRoutes.coversDefault(setOf("default")))
        assertTrue(DesktopVpnRoutes.coversDefault(setOf("0.0.0.0/0")))
        assertTrue(DesktopVpnRoutes.coversDefault(setOf("::/0")))
        assertTrue(DesktopVpnRoutes.coversDefault(setOf("0.0.0.0/1", "128.0.0.0/1")))
        assertTrue(DesktopVpnRoutes.coversDefault(setOf("::/1", "8000::/1")))
        assertFalse(DesktopVpnRoutes.coversDefault(setOf("0.0.0.0/1", "192.168.0.0/16")))
        assertFalse(DesktopVpnRoutes.coversDefault(setOf("10.0.0.0/8")))
        assertFalse(DesktopVpnRoutes.coversDefault(emptySet()))
    }
}
