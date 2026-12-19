package ru.ozero.desktop.engines.singbox

import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.api.parallel.Resources

@ResourceLock(Resources.SYSTEM_PROPERTIES)
class BundledSingboxRuntimePlatformMatrixTest {
    @Test
    fun `absent platform properties reject extraction before opening a bundle`() {
        withPlatform("Linux", "amd64") {
            System.clearProperty("os.name")
            assertThrows(UnsupportedOperationException::class.java) { SingboxPolicyTunRunner.extractBundled() }
            System.clearProperty("os.arch")
            assertThrows(IllegalArgumentException::class.java) { BundledSingboxRuntime.extract() }
        }
    }

    @Test
    fun `extraction rejects unsupported architecture before resource creation`() {
        withPlatform("Linux", "aarch64") {
            val failure = assertThrows(IllegalArgumentException::class.java) {
                BundledSingboxRuntime.extract()
            }
            assertTrue(failure.message.orEmpty().contains("x64 only"))
        }
    }

    @Test
    fun `extraction rejects unsupported operating system after architecture validation`() {
        withPlatform("FreeBSD", "amd64") {
            val failure = assertThrows(UnsupportedOperationException::class.java) {
                BundledSingboxRuntime.extract()
            }
            assertTrue(failure.message.orEmpty().contains("Windows and Linux x64 only"))
        }
    }

    private fun withPlatform(os: String, architecture: String, block: () -> Unit) {
        val previousOs = System.getProperty("os.name")
        val previousArchitecture = System.getProperty("os.arch")
        try {
            System.setProperty("os.name", os)
            System.setProperty("os.arch", architecture)
            block()
        } finally {
            if (previousOs == null) System.clearProperty("os.name") else System.setProperty("os.name", previousOs)
            if (previousArchitecture == null) {
                System.clearProperty("os.arch")
            } else {
                System.setProperty("os.arch", previousArchitecture)
            }
        }
    }
}
