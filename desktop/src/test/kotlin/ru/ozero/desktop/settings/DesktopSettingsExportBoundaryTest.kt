package ru.ozero.desktop.settings

import java.io.IOException
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class DesktopSettingsExportBoundaryTest {
    @TempDir
    lateinit var root: Path

    private val password = "test export password".toCharArray()
    private val data = DesktopBackupData(DesktopUserPreferences(), emptyList())

    @Test
    fun `exporters reject filesystem roots without producing temporary files`() {
        FileSystems.newFileSystem(root.resolve("empty.zip"), mapOf("create" to "true")).use { archive ->
            val destination = archive.getPath("/")
            val settings = DesktopPreferencesStore(root.resolve("settings"))
            val routing = DesktopRoutingPolicyStore(root.resolve("routing"))
            val backupError = assertThrows(IOException::class.java) {
                DesktopBackupArchive.write(destination, data, password)
            }
            val preferenceError = assertThrows(IOException::class.java) { settings.exportBackup(destination) }
            val policyError = assertThrows(IOException::class.java) { routing.exportPolicy(destination) }
            assertEquals("Backup file must have a parent directory", backupError.message)
            assertEquals(backupError.message, preferenceError.message)
            assertEquals("Routing policy export path must have a parent directory", policyError.message)
            Files.list(destination).use { assertEquals(0L, it.count()) }
        }
    }

    @Test
    fun `policy export removes staged files when a filesystem lacks private permissions`() {
        FileSystems.newFileSystem(root.resolve("shared.zip"), mapOf("create" to "true")).use { archive ->
            val directory = Files.createDirectory(archive.getPath("/settings"))
            val destination = Files.writeString(directory.resolve("previous.json"), "original")
            val routing = DesktopRoutingPolicyStore(directory.resolve("live.json"))
            val error = assertThrows(IOException::class.java) {
                routing.exportPolicy(destination, DesktopRoutingPolicyStore.defaultPolicy())
            }
            assertEquals("Filesystem does not support private settings ACLs", error.message)
            assertEquals("original", Files.readString(destination))
            Files.list(directory).use { assertEquals(listOf(destination), it.toList()) }
        }
    }

    @Test
    fun `an oversized settings payload cannot overwrite a previous archive`() {
        val destination = Files.writeString(root.resolve("archive"), "original")
        val ids = mutableListOf("first")
        val preferences = DesktopUserPreferences(singboxChainProfileIds = ids)
        ids.add("a".repeat(6_300_000))
        val failure = assertThrows(IllegalArgumentException::class.java) {
            DesktopBackupArchive.write(destination, data.copy(preferences = preferences), password)
        }
        assertEquals("Backup data exceeds the size limit", failure.message)
        assertEquals("original", Files.readString(destination))
        Files.list(root).use { assertEquals(listOf(destination), it.toList()) }
    }

    @Test
    fun `archive within the outer file limit still enforces the plaintext limit`() {
        val path = root.resolve("archive")
        val json = versionSixDocument().toString().padEnd(6_300_001)
        Files.write(path, legacyArchive(json, 6, password))
        val failure = assertThrows(IOException::class.java) { DesktopBackupArchive.read(path, password) }
        assertEquals("Backup data exceeds the size limit", failure.message)
    }
}
