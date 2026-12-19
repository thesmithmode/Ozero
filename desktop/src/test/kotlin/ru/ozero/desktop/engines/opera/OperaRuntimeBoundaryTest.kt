package ru.ozero.desktop.engines.opera

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.api.parallel.Resources

class OperaRuntimeBoundaryTest {
    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    fun `system runtime admits only supported OS and architecture pairs`() {
        val os = System.getProperty("os.name")
        val arch = System.getProperty("os.arch")
        val runtime = OperaDesktopRuntime.system()
        try {
            for (platform in listOf("Windows 11", "Linux", "macOS")) {
                System.setProperty("os.name", platform)
                assertEquals(platform == "Windows 11", runtime.isWindows())
                for (cpu in listOf("X64", "amd64", "x86_64", "arm64")) {
                    System.setProperty("os.arch", cpu)
                    assertEquals(platform != "macOS" && cpu != "arm64", runtime.isSupportedPlatform())
                }
            }
        } finally {
            System.setProperty("os.name", os)
            System.setProperty("os.arch", arch)
        }
    }

    @Test
    fun `stored server addresses reject overflow and empty octets without truncating valid limits`() {
        val valid = OperaServerAddress.fromFields(" node.example ", " 0.1.254.255 ", " 65535 ")
        assertEquals("node.example,0.1.254.255:65535", valid.toStoredValue())
        for (ip in listOf("1..2.3", "1.2.3.", "2147483648.1.2.3", "1.2.3.256")) {
            val error = assertThrows(IllegalArgumentException::class.java) {
                OperaServerAddress.fromFields("node.example", ip, "443")
            }
            assertEquals("Invalid Opera server IPv4 address", error.message)
        }
    }
}
