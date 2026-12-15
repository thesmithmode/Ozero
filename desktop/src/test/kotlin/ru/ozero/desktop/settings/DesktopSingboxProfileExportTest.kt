package ru.ozero.desktop.settings

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class DesktopSingboxProfileExportTest {
    @TempDir
    lateinit var temp: Path

    @Test
    fun `exports a validated profile verbatim with private permissions`() {
        val target = temp.resolve("profile.json")

        DesktopSingboxProfileExport().write(target, PROFILE_JSON)

        assertEquals(PROFILE_JSON, Files.readString(target))
        val permissions = runCatching { Files.getPosixFilePermissions(target) }.getOrNull() ?: return
        assertEquals(
            setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
            permissions,
        )
    }

    @Test
    fun `rejects invalid profiles without replacing existing export`() {
        val target = temp.resolve("profile.json")
        Files.writeString(target, "previous profile")

        assertThrows(IOException::class.java) {
            DesktopSingboxProfileExport().write(target, "{\"outbounds\":[]}")
        }

        assertEquals("previous profile", Files.readString(target))
    }

    @Test
    fun `preserves the prior file and removes temporary data when atomic replacement fails`() {
        val target = temp.resolve("profile.json")
        Files.writeString(target, "previous profile")
        val exporter = DesktopSingboxProfileExport { _, _ -> throw IOException("replacement failed") }

        assertThrows(IOException::class.java) { exporter.write(target, PROFILE_JSON) }

        assertEquals("previous profile", Files.readString(target))
        assertEquals(listOf(target), Files.list(temp).use { it.toList() })
    }

    @Test
    fun `rejects a symbolic link export target without touching its destination`() {
        val existing = temp.resolve("existing.json")
        val link = temp.resolve("profile.json")
        Files.writeString(existing, "prior data")
        assumeTrue(runCatching { Files.createSymbolicLink(link, existing.fileName) }.isSuccess)

        assertThrows(IOException::class.java) { DesktopSingboxProfileExport().write(link, PROFILE_JSON) }

        assertEquals("prior data", Files.readString(existing))
        assertTrue(Files.isSymbolicLink(link))
    }

    @Test
    fun `missing parent and unavailable atomic moves never publish a partial export`() {
        val target = temp.resolve("profile.json")
        val missing = temp.resolve("absent/profile.json")
        val failure =
            assertThrows(IOException::class.java) { DesktopSingboxProfileExport().write(missing, PROFILE_JSON) }
        assertEquals("Profile export directory is not available", failure.message)
        assertTrue(Files.notExists(missing.parent))

        Files.writeString(target, "original")
        val exporter = DesktopSingboxProfileExport { source, destination ->
            assertEquals(PROFILE_JSON, Files.readString(source))
            assertEquals(target, destination)
            throw java.nio.file.AtomicMoveNotSupportedException(source.toString(), destination.toString(), null)
        }
        val unsupported = assertThrows(IOException::class.java) { exporter.write(target, PROFILE_JSON) }
        assertEquals("Filesystem does not support atomic profile replacement", unsupported.message)
        assertTrue(unsupported.cause is java.nio.file.AtomicMoveNotSupportedException)
        assertEquals("original", Files.readString(target))
        assertEquals(listOf(target), Files.list(temp).use { it.toList() })
    }

    private companion object {
        val PROFILE_JSON = """
            {"log":{"level":"warn"},"inbounds":[{"type":"socks","listen":"127.0.0.1",
             "listen_port":10818}],"outbounds":[{"type":"vless","tag":"proxy","server":"node.example",
             "server_port":443,"uuid":"00000000-0000-4000-8000-000000000000"}]}
        """.trimIndent()
    }
}
