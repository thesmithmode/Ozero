package ru.ozero.desktop.vpn.core

import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class KaringLinuxXdgFilesystemTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `nested desktop handlers are inspected before unassociated handover`() {
        val applications = Files.createDirectories(root.resolve("applications"))
        val nested = Files.createDirectories(applications.resolve("vendor/tools"))
        val entry = nested.resolve("vpn.desktop")
        Files.writeString(entry, "[Desktop Entry]\nType=Application\nMimeType=text/plain;\n")
        assertTrue(KaringLinuxAssociation.noOtherSchemeHandler(applications))
        Files.writeString(entry, "[Desktop Entry]\nHidden=true\nMimeType=x-scheme-handler/karing;\n")
        assertFalse(KaringLinuxAssociation.noOtherSchemeHandler(applications))
        Files.writeString(entry, "[Desktop Entry]\nMimeType=text/plain;X-Scheme-Handler/Karing;\n")
        assertFalse(KaringLinuxAssociation.noOtherSchemeHandler(applications))
    }

    @Test
    fun `unreadable or oversized desktop data fails closed`() {
        val applications = Files.createDirectories(root.resolve("applications"))
        val entry = applications.resolve("other.desktop")
        Files.write(entry, byteArrayOf(0xc3.toByte(), 0x28))
        assertFalse(KaringLinuxAssociation.noOtherSchemeHandler(applications))
        Files.writeString(entry, "[Desktop Entry]\nName=Invalid\u0000\n")
        assertFalse(KaringLinuxAssociation.noOtherSchemeHandler(applications))
        Files.write(entry, ByteArray(65_537) { 32 })
        assertFalse(KaringLinuxAssociation.noOtherSchemeHandler(applications))
        Files.delete(entry)
        assertTrue(KaringLinuxAssociation.noOtherSchemeHandler(applications))
        Files.writeString(entry, "[Desktop Entry]\nMimeType=text/plain;\n")
        assertFalse(KaringLinuxAssociation.noOtherSchemeHandler(entry))
    }

    @Test
    fun `nested symlinked application directories cannot hide another handler`() {
        assumeTrue(System.getProperty("os.name").startsWith("Linux", ignoreCase = true))
        val applications = Files.createDirectories(root.resolve("applications"))
        val outside = Files.createDirectories(root.resolve("outside"))
        Files.writeString(outside.resolve("handler.desktop"), "[Desktop Entry]\nMimeType=x-scheme-handler/karing;\n")
        Files.createSymbolicLink(applications.resolve("linked"), outside)
        assertFalse(KaringLinuxAssociation.noOtherSchemeHandler(applications))
    }

    @Test
    fun `xdg mime files reject default added removed and desktop specific choices`() {
        val config = Files.createDirectories(root.resolve("config"))
        assertTrue(KaringLinuxAssociation.noExplicitSchemeChoice(config))
        val standard = config.resolve("mimeapps.list")
        Files.writeString(standard, "[Default Applications]\ntext/plain=editor.desktop;\n")
        assertTrue(KaringLinuxAssociation.noExplicitSchemeChoice(config))
        val desktopSpecific = config.resolve("mint-mimeapps.list")
        for (section in listOf("Default Applications", "Added Associations", "Removed Associations")) {
            Files.writeString(desktopSpecific, "[$section]\nx-scheme-handler/karing=other.desktop;\n")
            assertFalse(KaringLinuxAssociation.noExplicitSchemeChoice(config))
        }
        Files.write(desktopSpecific, ByteArray(65_537) { 32 })
        assertFalse(KaringLinuxAssociation.noExplicitSchemeChoice(config))
    }
}
