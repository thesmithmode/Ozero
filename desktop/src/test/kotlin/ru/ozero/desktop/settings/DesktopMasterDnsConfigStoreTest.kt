package ru.ozero.desktop.settings

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class DesktopMasterDnsConfigStoreTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun storesSensitiveTomlInPrivateFileAndRoundTripsResolvers() {
        val file = directory.resolve("masterdns.json")
        val config = DesktopMasterDnsConfig(
            configToml = "ENCRYPTION_KEY = \"test-secret\"\nDOMAINS = [\"example.com\"]",
            resolvers = listOf("1.1.1.1", "dns.example:443"),
        )

        DesktopMasterDnsConfigStore(file).save(config)

        assertEquals(config, DesktopMasterDnsConfigStore(file).load())
        if ("posix" in file.fileSystem.supportedFileAttributeViews()) {
            assertEquals(
                setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
                Files.getPosixFilePermissions(file),
            )
        }
    }

    @Test
    fun rejectsResolversContainingShellOrUrlSyntax() {
        assertThrows(IllegalArgumentException::class.java) {
            DesktopMasterDnsConfig(resolvers = listOf("https://dns.example"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            DesktopMasterDnsConfig(resolvers = listOf("dns.example;touch"))
        }
    }
}
