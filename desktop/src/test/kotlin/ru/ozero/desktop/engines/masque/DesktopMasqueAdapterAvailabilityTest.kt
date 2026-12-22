package ru.ozero.desktop.engines.masque

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir

class DesktopMasqueAdapterAvailabilityTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `missing executable reports unavailable without creating private workspace`() {
        val privateRoot = directory.resolve("private")
        val adapter = DesktopMasqueAdapter(directory.resolve("missing-usque"), privateRoot)

        assertEquals(MasqueAvailability.Unavailable("usque executable not found"), adapter.availability())
        assertFalse(Files.exists(privateRoot))
    }

    @Test
    fun `nonexecutable regular binary reports unavailable on Unix`() {
        assumeFalse(System.getProperty("os.name").lowercase().contains("win"))
        val binary = Files.createFile(directory.resolve("usque"))
        Files.setPosixFilePermissions(binary, setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE))
        val adapter = DesktopMasqueAdapter(binary, directory.resolve("private"))

        assertEquals(MasqueAvailability.Unavailable("usque is not executable"), adapter.availability())
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `Darwin does not bypass executable permission checks`() {
        val binary = Files.createFile(directory.resolve("usque"))
        Files.setPosixFilePermissions(binary, setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE))
        val original = System.getProperty("os.name")
        try {
            System.setProperty("os.name", "Darwin")
            val adapter = DesktopMasqueAdapter(binary, directory.resolve("private"))
            assertEquals(MasqueAvailability.Unavailable("usque is not executable"), adapter.availability())
        } finally {
            System.setProperty("os.name", original)
        }
    }
}
