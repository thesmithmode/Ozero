package ru.ozero.desktop.engines.singbox

import java.net.InetAddress
import java.net.NetworkInterface
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.api.parallel.Resources

class SingboxPolicyDeviceBoundaryTest {
    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    fun `non Linux configuration probe matches live loopback by interface name and display name`() {
        val loopback = checkNotNull(NetworkInterface.getByInetAddress(InetAddress.getLoopbackAddress()))
        withRoutingHost("Windows 11") {
            assertTrue(PlatformPolicyTunInterfaceProbe.isConfigured(loopback.name))
            loopback.displayName?.let { assertTrue(PlatformPolicyTunInterfaceProbe.isConfigured(it)) }
        }
    }

    @Test
    fun `absent interface is neither ready nor configured`() {
        val missing = "ozero-missing-device-name-exceeding-linux-limit"
        assertFalse(PlatformPolicyTunInterfaceProbe.isReady(missing))
        assertFalse(PlatformPolicyTunInterfaceProbe.isConfigured(missing))
    }
}
