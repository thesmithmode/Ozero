package ru.ozero.desktop.settings

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DesktopAutoStartSecurityMatrixTest {
    @Test
    fun `Linux enable refuses a symbolic link at the managed entry path`() = withLayout { root, configHome, launcher ->
        val directory = configHome.resolve("autostart")
        Files.createDirectories(directory)
        val victim = root.resolve("user-owned.desktop")
        Files.writeString(victim, "user content")
        val entry = directory.resolve("ozero.desktop")
        Files.createSymbolicLink(entry, victim)

        assertThrows(IOException::class.java) { manager(configHome, launcher).enable() }

        assertTrue(Files.isSymbolicLink(entry))
        assertEquals("user content", Files.readString(victim))
    }

    @Test
    fun `Linux disable leaves unmanaged files and directories untouched`() = withLayout { _, configHome, launcher ->
        val directory = configHome.resolve("autostart")
        Files.createDirectories(directory)
        val entry = directory.resolve("ozero.desktop")
        Files.writeString(entry, "[Desktop Entry]\nName=User entry\n")
        val manager = manager(configHome, launcher)

        assertThrows(IOException::class.java) { manager.disable() }
        assertEquals("[Desktop Entry]\nName=User entry\n", Files.readString(entry))

        Files.delete(entry)
        Files.createDirectory(entry)
        assertThrows(IOException::class.java) { manager.disable() }
        assertTrue(Files.isDirectory(entry))
    }

    @Test
    fun `Linux disable tolerates a missing managed entry`() = withLayout { _, configHome, launcher ->
        val manager = manager(configHome, launcher)

        manager.disable()

        assertFalse(Files.exists(configHome.resolve("autostart/ozero.desktop")))
    }

    @Test
    fun `availability requires an executable packaged launcher`() = withLayout { root, configHome, _ ->
        val regularNonExecutable = root.resolve("not-executable")
        Files.writeString(regularNonExecutable, "data")
        val missing = DesktopAutoStartManager(
            osName = "Linux",
            launcherProvider = { root.resolve("missing") },
            configHomeProvider = { configHome },
        )
        val notExecutable = DesktopAutoStartManager(
            osName = "Linux",
            launcherProvider = { regularNonExecutable },
            configHomeProvider = { configHome },
        )

        val expected =
            "Для запуска при входе установите пакет Ozero для Windows или Linux."
        assertEquals(expected, missing.availabilityError())
        assertEquals(expected, notExecutable.availabilityError())
    }

    private fun manager(configHome: Path, launcher: Path) = DesktopAutoStartManager(
        osName = "Linux",
        launcherProvider = { launcher },
        configHomeProvider = { configHome },
    )

    private fun withLayout(block: (Path, Path, Path) -> Unit) {
        val root = Files.createTempDirectory("ozero-autostart-security-")
        val configHome = root.resolve("config")
        val launcher = root.resolve("Ozero")
        Files.writeString(launcher, "packaged launcher")
        try {
            block(root, configHome, launcher)
        } finally {
            Files.walk(root).use { paths ->
                paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)
            }
        }
    }
}
