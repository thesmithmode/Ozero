package ru.ozero.desktop.engines.masque

import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir

class MasqueRevisionLinkBoundaryTest {
    @Test
    @DisabledOnOs(OS.WINDOWS)
    fun `linked marker and revision cannot establish readiness`(@TempDir directory: Path) {
        val marker = directory.resolve("ready")
        val revision = directory.resolve("ready.revision")
        val externalMarker = Files.writeString(directory.resolve("external-ready"), "ready")
        val valid = "0123456789abcdef".repeat(2)
        val externalRevision = Files.writeString(directory.resolve("external-revision"), valid)

        Files.createSymbolicLink(marker, externalMarker)
        Files.writeString(revision, valid)
        assertNull(readMasqueRevision(marker))

        Files.delete(marker)
        Files.writeString(marker, "ready")
        Files.delete(revision)
        Files.createSymbolicLink(revision, externalRevision)
        assertNull(readMasqueRevision(marker))

        Files.delete(revision)
        Files.writeString(revision, valid)
        assertEquals(valid, readMasqueRevision(marker))
    }
}
