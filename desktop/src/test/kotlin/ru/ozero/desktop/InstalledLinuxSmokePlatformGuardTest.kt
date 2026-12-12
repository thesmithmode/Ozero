package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test

class InstalledLinuxSmokePlatformGuardTest {
    @Test
    fun `installed lifecycle smoke rejects another platform before touching helper or network`() {
        val previousOsName = System.getProperty("os.name")
        try {
            System.setProperty("os.name", "Windows 11")

            val failure = runCatching { InstalledLinuxVpnLifecycleSmoke.run() }.exceptionOrNull()

            assertInstanceOf(IllegalStateException::class.java, failure)
            assertEquals("Installed Linux VPN smoke is available only on Linux", failure?.message)
        } finally {
            if (previousOsName == null) {
                System.clearProperty("os.name")
            } else {
                System.setProperty("os.name", previousOsName)
            }
        }
    }
}
