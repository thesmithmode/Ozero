package ru.ozero.desktop.vpn.windows

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WindowsEgressGuardIpv6ClassificationTest {
    @Test
    fun `IPv6 global-unicast classification allows global ranges and excludes documentation and unique-local`() {
        assertTrue(isGlobalUnicast("2606:4700:4700::1111"))
        assertFalse(isGlobalUnicast("2001:db8::1"))
        assertFalse(isGlobalUnicast("fc00::1"))
        assertFalse(isGlobalUnicast("ff02::1"))
    }

    private fun isGlobalUnicast(address: String): Boolean {
        val singleton = WindowsEgressGuard::class.java.getField("INSTANCE").get(null)
        val method = WindowsEgressGuard::class.java.getDeclaredMethod("isGlobalUnicast", String::class.java)
        method.isAccessible = true
        return method.invoke(singleton, address) as Boolean
    }
}
