package ru.ozero.desktop.settings

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.api.parallel.Resources

@EnabledOnOs(OS.LINUX)
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class DesktopAutoStartRegistrationTest {
    @TempDir
    lateinit var home: Path

    @Test
    fun `journal admits only necessary managed standard login changes`() = isolatedHome { manager ->
        val target = manager.xdgDesktopEntryPath()
        assertTrue(target.startsWith(home))
        assertTrue(manager.canJournalXdgRegistration(enabled = true))
        assertFalse(manager.canJournalXdgRegistration(enabled = false))
        val alternate = DesktopAutoStartManager("Linux", { launcher() }, { home.resolve("alternate") })
        alternate.enable()
        assertFalse(alternate.canJournalXdgRegistration(enabled = true))
        assertFalse(alternate.canJournalXdgRegistration(enabled = false))
        val unsupported = DesktopAutoStartManager("Other", { launcher() }, { home })
        assertFalse(unsupported.canJournalXdgRegistration(enabled = true))

        manager.enable()
        assertFalse(manager.canJournalXdgRegistration(enabled = true))
        assertTrue(manager.canJournalXdgRegistration(enabled = false))
        val original = Files.readString(target)
        Files.writeString(target, original.replace("X-GNOME-Autostart-enabled=true", "X-GNOME-Autostart-enabled=false"))
        assertTrue(manager.canJournalXdgRegistration(enabled = true))
        assertTrue(manager.canJournalXdgRegistration(enabled = false))
        val unavailable = DesktopAutoStartManager("Linux", { null }, { DesktopPaths.current.configHome })
        assertFalse(unavailable.canJournalXdgRegistration(enabled = true))
        assertTrue(unavailable.canJournalXdgRegistration(enabled = false))

        Files.writeString(target, "[Desktop Entry]\nName=Unmanaged\n")
        assertFalse(manager.canJournalXdgRegistration(enabled = true))
        assertFalse(manager.canJournalXdgRegistration(enabled = false))
    }

    @Test
    fun `rollback restores exact snapshot or removes only own entry`() = isolatedHome { manager ->
        val target = manager.xdgDesktopEntryPath()
        assertNull(manager.snapshotXdgRegistration())
        manager.enable()
        val original = checkNotNull(manager.snapshotXdgRegistration())
        manager.restoreXdgBackupSnapshot(null)
        assertFalse(Files.exists(target))
        manager.restoreXdgBackupSnapshot(original)
        assertArrayEquals(original, manager.snapshotXdgRegistration())
        val foreign = "[Desktop Entry]\nName=Unmanaged\n".toByteArray()
        Files.write(target, foreign)
        for (snapshot in listOf(null, original)) {
            assertThrows(IOException::class.java) { manager.restoreXdgBackupSnapshot(snapshot) }
            assertArrayEquals(foreign, Files.readAllBytes(target))
        }
    }

    @Test
    fun `saved login recovery refuses invalid registration rollback`() = isolatedHome { manager ->
        val target = manager.xdgDesktopEntryPath()
        val unavailable = DesktopAutoStartManager("Linux", { null }, { DesktopPaths.current.configHome })
        assertEquals(DesktopAutoStartManager.PACKAGED_APP_REQUIRED, unavailable.checkSavedRegistrationAtLaunch())
        assertFalse(Files.exists(target))
        assertNull(manager.checkSavedRegistrationAtLaunch())
        assertTrue(manager.isRegisteredForCurrentLauncher())
        val original = checkNotNull(manager.snapshotXdgRegistration())
        assertThrows(IllegalArgumentException::class.java) {
            manager.restoreXdgBackupSnapshot(ByteArray(65_537))
        }
        val unsupported = DesktopAutoStartManager("Other", { launcher() }, { DesktopPaths.current.configHome })
        assertThrows(IllegalStateException::class.java) { unsupported.restoreXdgBackupSnapshot(null) }
        assertArrayEquals(original, manager.snapshotXdgRegistration())
    }

    private fun launcher(): Path {
        val path = home.resolve("Ozero")
        if (Files.notExists(path)) Files.writeString(path, "synthetic launcher")
        Files.setPosixFilePermissions(path, setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_EXECUTE))
        return path
    }

    private fun isolatedHome(block: (DesktopAutoStartManager) -> Unit) {
        listOf("XDG_CONFIG_HOME", "XDG_STATE_HOME", "XDG_DATA_HOME", "APPDATA", "LOCALAPPDATA").forEach {
            assumeTrue(System.getenv(it).isNullOrBlank(), "$it redirects desktop stores")
        }
        val previous = System.getProperty("user.home")
        System.setProperty("user.home", home.toString())
        try {
            val config = DesktopPaths.current.configHome
            check(config.startsWith(home))
            block(DesktopAutoStartManager("Linux", { launcher() }, { config }))
        } finally {
            if (previous == null) System.clearProperty("user.home") else System.setProperty("user.home", previous)
        }
    }
}
