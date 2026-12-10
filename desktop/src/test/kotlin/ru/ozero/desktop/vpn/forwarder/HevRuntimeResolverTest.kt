package ru.ozero.desktop.vpn.forwarder

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class HevRuntimeResolverTest {
    @Test
    fun `Linux identity reads pinned packaged metadata and has no wintun dependency`() {
        withSystemProperties("Linux", "amd64") {
            val identity = HevRuntimeResolver.current()

            assertEquals("2.20.0-ozero.1", identity.version)
            assertEquals(HevRuntimePlatform.LINUX_X86_64, identity.platform)
            assertTrue(identity.executableSha256.matches(Regex("[a-f0-9]{64}")))
            assertNull(identity.wintunDllSha256)
        }
    }

    @Test
    fun `Windows identity uses pinned executable and wintun metadata`() {
        withSystemProperties("Windows 11", "x86_64") {
            val identity = HevRuntimeResolver.current()

            assertEquals("2.20.0", identity.version)
            assertEquals(HevRuntimePlatform.WINDOWS_X86_64, identity.platform)
            assertEquals("b7baaaa87de590ec169808e5aba1fc40ebbd47baaaa870b5e8dbac52cf71edfc", identity.executableSha256)
            assertEquals("e5da8447dc2c320edc0fc52fa01885c103de8c118481f683643cacc3220dafce", identity.wintunDllSha256)
        }
    }

    @Test
    fun `resolver rejects unsupported architecture before platform selection`() {
        withSystemProperties("Plan 9", "aarch64") {
            val failure = assertThrows(IllegalArgumentException::class.java) { HevRuntimeResolver.current() }

            assertEquals("HEV runtime is packaged only for x86_64", failure.message)
        }
    }

    @Test
    fun `resolver rejects supported architecture on unsupported operating system`() {
        withSystemProperties("FreeBSD", "amd64") {
            val failure = assertThrows(UnsupportedOperationException::class.java) { HevRuntimeResolver.current() }

            assertEquals("HEV runtime is packaged only for Linux x86_64 and Windows x64", failure.message)
        }
    }

    private fun withSystemProperties(osName: String, architecture: String, action: () -> Unit) {
        val originalOs = System.getProperty("os.name")
        val originalArchitecture = System.getProperty("os.arch")
        try {
            System.setProperty("os.name", osName)
            System.setProperty("os.arch", architecture)
            action()
        } finally {
            if (originalOs == null) System.clearProperty("os.name") else System.setProperty("os.name", originalOs)
            if (originalArchitecture == null) {
                System.clearProperty("os.arch")
            } else {
                System.setProperty("os.arch", originalArchitecture)
            }
        }
    }
}
