package ru.ozero.desktop.vpn.core

import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class KaringLinuxAssociationRecoveryTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `uninstalled handler stays unavailable while the user's saved choice remains`() {
        val applications = root.resolve("User data").resolve("applications")
        val config = root.resolve("User settings")
        assertTrue(KaringLinuxAssociation.noOtherSchemeHandler(applications))
        assertTrue(KaringLinuxAssociation.noExplicitSchemeChoice(config))

        Files.createDirectories(applications)
        Files.createDirectories(config)
        Files.writeString(applications.resolve("README.txt"), "Applications")
        val editor = applications.resolve("editor.desktop")
        Files.writeString(editor, "[Desktop Entry]\nType=Application\nName=Text Editor\nMimeType=text/plain;\n")
        val choice = config.resolve("defaults.list")
        Files.writeString(choice, "# User-selected default\n\n[Default Applications]\ntext/plain=editor.desktop;\n")
        assertTrue(KaringLinuxAssociation.noOtherSchemeHandler(applications))
        assertTrue(KaringLinuxAssociation.noExplicitSchemeChoice(config))

        val handler = applications.resolve("karing.desktop")
        Files.writeString(
            handler,
            "[Desktop Entry]\nType=Application\nName=Karing\nMimeType=x-scheme-handler/karing;\n",
        )
        Files.writeString(choice, "[Default Applications]\nx-scheme-handler/karing=karing.desktop;\n")
        assertFalse(KaringLinuxAssociation.noOtherSchemeHandler(applications))
        assertFalse(KaringLinuxAssociation.noExplicitSchemeChoice(config))

        Files.delete(handler)
        assertTrue(KaringLinuxAssociation.noOtherSchemeHandler(applications))
        assertFalse(KaringLinuxAssociation.noExplicitSchemeChoice(config))

        Files.writeString(choice, "[Default Applications]\ntext/plain=editor.desktop;\n")
        assertTrue(KaringLinuxAssociation.noExplicitSchemeChoice(config))
    }

    @Test
    fun `temporarily unavailable desktop settings are read again when restored`() {
        val dir = root.resolve("Desktop session")
        Files.writeString(dir, "User configuration temporarily unavailable")
        assertFalse(KaringLinuxAssociation.noExplicitSchemeChoice(dir))
        Files.delete(dir)
        Files.createDirectory(dir)
        val choice = dir.resolve("mimeapps.list")
        Files.createDirectory(choice)
        assertFalse(KaringLinuxAssociation.noExplicitSchemeChoice(dir))
        Files.delete(choice)
        Files.writeString(choice, "[Default Applications]\nimage/png=viewer.desktop;\n")
        assertTrue(KaringLinuxAssociation.noExplicitSchemeChoice(dir))

        Files.writeString(choice, "[Default Applications]\nx-scheme-handler/karing=karing.desktop;\n")
        assertFalse(KaringLinuxAssociation.noExplicitSchemeChoice(dir))
        Files.delete(choice)
        assertTrue(KaringLinuxAssociation.noExplicitSchemeChoice(dir))
    }
}
