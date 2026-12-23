package ru.ozero.desktop.settings

import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir

@EnabledOnOs(OS.LINUX)
class DesktopAutoStartLinuxRecoveryTest {
    @Test
    fun `moved launcher with escaped path is repaired without overwriting custom commands`(
        @TempDir root: java.nio.file.Path,
    ) {
        val oldDirectory = Files.createDirectory(root.resolve("old % \$ \" ` \\ tab\tline\n"))
        var launcher = Files.writeString(oldDirectory.resolve("Ozero"), "launcher")
        Files.setPosixFilePermissions(
            launcher,
            setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_EXECUTE),
        )
        val manager = DesktopAutoStartManager("Linux", { launcher }, { root })
        val entry = root.resolve("autostart/ozero.desktop")
        manager.enable()
        val oldEntry = Files.readString(entry)
        assertTrue(manager.isRegisteredForCurrentLauncher())
        launcher = Files.move(launcher, root.resolve("Ozero"))
        assertFalse(manager.isRegisteredForCurrentLauncher())
        manager.enable()
        val repaired = Files.readString(entry)
        assertTrue(repaired.contains("Exec=\"$launcher\""))
        assertTrue(manager.isRegisteredForCurrentLauncher())

        val custom = oldEntry.replace("Exec=", "Exec=custom-wrapper ")
        Files.writeString(entry, custom)
        manager.enable()
        assertEquals(custom, Files.readString(entry))
    }

    @Test
    fun `unavailable launcher preserves registration and unmanaged entry cannot be removed`(
        @TempDir root: java.nio.file.Path,
    ) {
        val launcher = Files.writeString(root.resolve("Ozero"), "launcher")
        Files.setPosixFilePermissions(
            launcher,
            setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_EXECUTE),
        )
        var available = true
        val manager = DesktopAutoStartManager("Linux", { launcher.takeIf { available } }, { root })
        val entry = root.resolve("autostart/ozero.desktop")
        manager.enable()
        val registered = Files.readString(entry)
        available = false
        assertFalse(manager.isRegisteredForCurrentLauncher())
        assertThrows(java.io.IOException::class.java) { manager.enable() }
        assertEquals(registered, Files.readString(entry))
        val custom = registered.replace(DesktopAutoStartManager.MANAGED_MARKER, "# custom")
        Files.writeString(entry, custom)
        assertThrows(java.io.IOException::class.java) { manager.disable() }
        assertEquals(custom, Files.readString(entry))
    }
}
