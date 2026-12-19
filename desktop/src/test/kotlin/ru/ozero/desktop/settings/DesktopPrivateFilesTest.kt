package ru.ozero.desktop.settings

import java.net.URI
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir

class DesktopPrivateFilesTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `non POSIX provider uses its own defaults even on Linux`() {
        val uri = URI.create("jar:" + directory.resolve("store.zip").toUri())
        FileSystems.newFileSystem(uri, mapOf("create" to "true")).use { provider ->
            assertFalse("posix" in provider.supportedFileAttributeViews())
            val parent = Files.createDirectory(provider.getPath("/settings"))
            DesktopPrivateFiles.restrictDirectory(parent)
            val file = DesktopPrivateFiles.create(parent.resolve("log"))
            DesktopPrivateFiles.restrictFile(file)
            val temporary = DesktopPrivateFiles.temporary(parent, "profile-", ".tmp")
            Files.writeString(temporary, "test")
            assertEquals("test", Files.readString(temporary))
            assertEquals(0L, Files.size(file))
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `POSIX creation and repair prohibit access by group and others`() {
        DesktopPrivateFiles.restrictDirectory(directory)
        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(directory)))
        val file = DesktopPrivateFiles.create(directory.resolve("log"))
        val temporary = DesktopPrivateFiles.temporary(directory, "profile-", ".tmp")
        for (path in listOf(file, temporary)) {
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(path)))
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-r--r--"))
            DesktopPrivateFiles.restrictFile(path)
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(path)))
        }
    }
}
