package ru.ozero.desktop.vpn.linux

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class LinuxDesktopEngineRegistryTest {
    @Test
    fun `unknown engine is reported as unsupported without probing platform capabilities`() {
        val originalOsName = System.getProperty("os.name")
        try {
            System.setProperty("os.name", "Windows 11")

            val result = LinuxDesktopEngineRegistry.availability("unknown")

            assertEquals("unknown", result.id)
            assertFalse(result.available)
            assertEquals("Unsupported Linux desktop VPN engine", result.reason)
        } finally {
            restoreOsName(originalOsName)
        }
    }

    @Test
    fun `known engine is unavailable away from Linux`() {
        val originalOsName = System.getProperty("os.name")
        try {
            System.setProperty("os.name", "Windows 11")

            val result = LinuxDesktopEngineRegistry.availability(LinuxDesktopEngineRegistry.BYEDPI_ID)

            assertEquals(LinuxDesktopEngineRegistry.BYEDPI_ID, result.id)
            assertFalse(result.available)
            assertEquals("ByeDPI full-tunnel runtime is Linux-only", result.reason)
            assertEquals(listOf(result), LinuxDesktopEngineRegistry.availableEngines())
        } finally {
            restoreOsName(originalOsName)
        }
    }

    @Test
    fun `engine creation validates its identifier before platform selection`() {
        val originalOsName = System.getProperty("os.name")
        try {
            System.setProperty("os.name", "Windows 11")

            val failure = assertThrows(IllegalArgumentException::class.java) {
                LinuxDesktopEngineRegistry.create("unknown")
            }

            assertEquals("Unsupported Linux desktop VPN engine", failure.message)
        } finally {
            restoreOsName(originalOsName)
        }
    }

    @Test
    fun `engine creation refuses the Linux runtime on other operating systems`() {
        val originalOsName = System.getProperty("os.name")
        try {
            System.setProperty("os.name", "Windows 11")

            val failure = assertThrows(IllegalStateException::class.java) {
                LinuxDesktopEngineRegistry.create(LinuxDesktopEngineRegistry.BYEDPI_ID)
            }

            assertEquals("ByeDPI full-tunnel runtime is Linux-only", failure.message)
        } finally {
            restoreOsName(originalOsName)
        }
    }

    @Test
    fun `engine availability reports current bundled runtime capabilities on Linux`() {
        val originalOsName = System.getProperty("os.name")
        try {
            System.setProperty("os.name", "Linux")
            val capabilities = ru.ozero.desktop.engines.byedpi.ByeDpiDesktopSupport.currentCapabilities()

            val result = LinuxDesktopEngineRegistry.availability(LinuxDesktopEngineRegistry.BYEDPI_ID)

            assertEquals(capabilities.availableForFullTunnel, result.available)
            assertEquals(capabilities.reason, result.reason)
            assertEquals(LinuxDesktopEngineRegistry.BYEDPI_ID, result.id)

            if (capabilities.availableForFullTunnel) {
                val runtime = LinuxDesktopEngineRegistry.create(LinuxDesktopEngineRegistry.BYEDPI_ID)
                assertEquals(LinuxDesktopEngineRegistry.BYEDPI_ID, runtime.id)
                runtime.close()
            } else {
                val failure = assertThrows(IllegalStateException::class.java) {
                    LinuxDesktopEngineRegistry.create(LinuxDesktopEngineRegistry.BYEDPI_ID)
                }
                assertEquals(capabilities.reason, failure.message)
            }

            if (capabilities.availableForFullTunnel) {
                val runtime = LinuxDesktopEngineRegistry.create(LinuxDesktopEngineRegistry.BYEDPI_ID)
                assertEquals(LinuxDesktopEngineRegistry.BYEDPI_ID, runtime.id)
                runtime.close()
            } else {
                val failure = assertThrows(IllegalStateException::class.java) {
                    LinuxDesktopEngineRegistry.create(LinuxDesktopEngineRegistry.BYEDPI_ID)
                }
                assertEquals(capabilities.reason, failure.message)
            }
        } finally {
            restoreOsName(originalOsName)
        }
    }

    private fun restoreOsName(originalOsName: String?) {
        if (originalOsName == null) System.clearProperty("os.name") else System.setProperty("os.name", originalOsName)
    }
}
