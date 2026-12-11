package ru.ozero.desktop.vpn.windows

import java.lang.reflect.InvocationTargetException
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Exercises the reserved IPv4 prefixes used to admit Telegram underlay destinations. */
class WindowsEgressGuardIpv4ReservedPrefixMatrixTest {
    @Test
    fun `global unicast decision rejects reserved ranges and accepts nearby public addresses`() {
        val reservedAddresses = listOf(
            "0.1.2.3",       // 0.0.0.0/8
            "10.23.45.67",    // 10.0.0.0/8
            "127.1.2.3",      // 127.0.0.0/8
            "169.254.1.2",    // 169.254.0.0/16
            "192.0.0.1",      // 192.0.0.0/24
            "192.0.2.1",      // 192.0.2.0/24
            "192.88.99.1",    // 192.88.99.0/24
            "192.168.1.2",    // 192.168.0.0/16
            "198.51.100.1",   // 198.51.100.0/24
            "203.0.113.1",    // 203.0.113.0/24
        )
        reservedAddresses.forEach { address ->
            assertFalse(isGlobalUnicast(address), address)
        }

        val publicAddressesBesideReservedRanges = listOf(
            "1.1.1.1",
            "11.0.0.1",
            "126.255.255.254",
            "169.253.255.255",
            "192.0.1.0",
            "192.0.3.0",
            "192.88.98.255",
            "192.88.100.0",
            "192.169.0.1",
            "198.51.99.255",
            "198.51.101.0",
            "203.0.112.255",
            "203.0.114.0",
        )
        publicAddressesBesideReservedRanges.forEach { address ->
            assertTrue(isGlobalUnicast(address), address)
        }
    }

    private fun isGlobalUnicast(address: String): Boolean {
        val method = WindowsEgressGuard::class.java.getDeclaredMethod("isGlobalUnicast", String::class.java)
            .apply { isAccessible = true }
        return try {
            method.invoke(WindowsEgressGuard, address) as Boolean
        } catch (failure: InvocationTargetException) {
            throw failure.targetException
        }
    }
}
