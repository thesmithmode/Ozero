package ru.ozero.desktop.vpn.windows.service

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class WindowsLockedClassifierFileNativeTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `real Windows handle accepts a trusted digest and prevents mutation while hashing`() {
        assumeTrue(System.getProperty("os.name").startsWith("Windows", ignoreCase = true))
        val image = directory.resolve("sing-box.exe").toAbsolutePath()
        val original = "trusted classifier fixture".toByteArray()
        Files.write(image, original)
        val digest = MessageDigest.getInstance("SHA-256").digest(original)
        val verified = WindowsLockedClassifierFile.matches(image, digest, JnaWindowsNetworkServiceNativeCalls()) {
            assertThrows(IOException::class.java) { Files.move(image, directory.resolve("moved.exe")) }
            assertThrows(IOException::class.java) { Files.write(image, "replacement".toByteArray()) }
        }
        assertTrue(verified)
        Files.write(image, "replacement".toByteArray())
        assertFalse(WindowsLockedClassifierFile.matches(image, digest))
    }
}
