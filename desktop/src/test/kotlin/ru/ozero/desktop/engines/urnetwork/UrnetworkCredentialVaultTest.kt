package ru.ozero.desktop.engines.urnetwork

import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class UrnetworkCredentialVaultTest {
    @TempDir lateinit var directory: Path

    @Test fun `windows persists only protected data and supports deletion`() {
        val protector = object : UrnetworkDataProtector {
            override fun protect(value: ByteArray) = value.map { (it.toInt() xor 0x55).toByte() }.toByteArray()
            override fun unprotect(value: ByteArray) = protect(value)
        }
        val vault = WindowsUrnetworkCredentialVault(directory, protector)
        val secret = "private credential".toByteArray()
        assertNull(vault.load())
        vault.save(secret)
        assertArrayEquals(secret, vault.load())
        assertEquals(false, Files.readAllBytes(directory.resolve("urnetwork-credentials.dpapi")).contentEquals(secret))
        vault.clear()
        assertNull(vault.load())
    }

    @Test fun `linux persists private file scoped to profile and clears it`() {
        val vault = LinuxUrnetworkCredentialVault(directory)
        val other = LinuxUrnetworkCredentialVault(directory.resolve("other"))
        val record = "identity and client identifier".toByteArray()
        assertNull(vault.load())
        vault.save(record)
        assertArrayEquals(record, vault.load())
        assertNull(other.load())
        val file = directory.resolve("urnetwork-identity.json")
        if ("posix" in file.fileSystem.supportedFileAttributeViews()) {
            assertEquals(
                setOf(
                    java.nio.file.attribute.PosixFilePermission.OWNER_READ,
                    java.nio.file.attribute.PosixFilePermission.OWNER_WRITE,
                ),
                Files.getPosixFilePermissions(file),
            )
            Files.setPosixFilePermissions(
                file,
                setOf(
                    java.nio.file.attribute.PosixFilePermission.OWNER_READ,
                    java.nio.file.attribute.PosixFilePermission.GROUP_READ,
                ),
            )
            assertThrows(UrnetworkVaultUnavailable::class.java) { vault.load() }
        }
        vault.clear()
        assertNull(vault.load())
    }
}
