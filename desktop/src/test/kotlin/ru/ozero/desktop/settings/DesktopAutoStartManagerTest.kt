package ru.ozero.desktop.settings

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DesktopAutoStartManagerTest {
    @Test
    fun `Linux autostart writes a managed XDG entry and removes only that entry`() = withLauncher { root, launcher ->
        val configHome = root.resolve("config")
        val manager = DesktopAutoStartManager(
            osName = "Linux",
            launcherProvider = { launcher },
            configHomeProvider = { configHome },
        )
        val entry = configHome.resolve("autostart/ozero.desktop")

        manager.enable()

        val content = Files.readString(entry)
        val escapedLauncher = launcher.toString()
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("$", "\\$")
            .replace("`", "\\`")
            .replace("\\", "\\\\")
            .replace("%", "%%")
        assertTrue(content.contains("Exec=\"$escapedLauncher\""))
        assertTrue(content.contains("X-Ozero-Managed=true"))
        assertTrue(manager.isEnabled())

        manager.disable()
        assertFalse(Files.exists(entry))
        assertFalse(manager.isEnabled())
    }

    @Test
    fun `Linux literal percent and dollar in the install name survive desktop entry expansion`() =
        withLauncher { root, launcher ->
            val renamed = Files.move(launcher, root.resolve("Ozero 100% \$ build"))
            val manager = DesktopAutoStartManager("Linux", { renamed }, { root })
            manager.enable()
            val entry = Files.readAllLines(root.resolve("autostart/ozero.desktop"))
            val command = entry.single { it.startsWith("Exec=") }
            assertTrue(command.endsWith("Ozero 100%% \\\\\$ build\""))
        }

    @Test
    fun `Linux autostart does not replace an unmanaged entry`() = withLauncher { root, launcher ->
        val configHome = root.resolve("config")
        val entry = configHome.resolve("autostart/ozero.desktop")
        Files.createDirectories(entry.parent)
        Files.writeString(entry, "[Desktop Entry]\nName=User entry\n")
        val manager = DesktopAutoStartManager(
            osName = "Linux",
            launcherProvider = { launcher },
            configHomeProvider = { configHome },
        )

        assertThrows(java.io.IOException::class.java) { manager.enable() }
        assertEquals("[Desktop Entry]\nName=User entry\n", Files.readString(entry))
    }

    @Test
    fun `Windows autostart uses a quoted per-user Run command and removes it`() = withLauncher { _, launcher ->
        val registry = RecordingWindowsRunRegistry()
        val manager = DesktopAutoStartManager(
            osName = "Windows 11",
            launcherProvider = { launcher },
            windowsRunRegistry = registry,
        )

        manager.enable()

        assertTrue(registry.contains("Ozero VPN"))
        assertEquals("\"${launcher}\"", registry.values["Ozero VPN"])
        assertTrue(manager.isEnabled())

        manager.disable()
        assertFalse(registry.contains("Ozero VPN"))
    }

    @Test
    fun `unsupported and unpackaged launches return explicit errors`() {
        val unsupported = DesktopAutoStartManager(
            osName = "macOS",
            launcherProvider = { null },
        )
        val unpackaged = DesktopAutoStartManager(
            osName = "Linux",
            launcherProvider = { null },
        )

        assertEquals("Запуск при входе поддерживается только в Windows и Linux.", unsupported.availabilityError())
        assertEquals(
            "Для запуска при входе установите пакет Ozero для Windows или Linux.",
            unpackaged.availabilityError(),
        )
    }

    @Test
    fun `packaged launchers follow native jpackage layouts`() = withLauncher { root, file ->
        val windows = root.resolve("runtime")
        val linux = root.resolve("lib/runtime")
        val exe = root.resolve("Ozero.exe")
        val binary = Files.createDirectories(root.resolve("bin")).resolve("Ozero")
        assertEquals(null, DesktopAutoStartManager.defaultPackagedLauncher("Windows 11", windows))
        Files.move(file, exe)
        assertEquals(exe, DesktopAutoStartManager.defaultPackagedLauncher("Windows 11", windows))
        assertEquals(null, DesktopAutoStartManager.defaultPackagedLauncher("Linux", linux))
        Files.move(exe, binary)
        assertEquals(binary, DesktopAutoStartManager.defaultPackagedLauncher("Linux", linux))
        assertEquals(null, DesktopAutoStartManager.defaultPackagedLauncher("Other", linux))
        assertEquals(null, DesktopAutoStartManager.defaultPackagedLauncher("Linux", root.root))
        assertEquals(null, DesktopAutoStartManager.defaultPackagedLauncher("Linux", root.root.resolve("runtime")))
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledOnOs(org.junit.jupiter.api.condition.OS.LINUX)
    fun `autostart rejects links to managed entries`() = withLauncher { root, file ->
        val manager = DesktopAutoStartManager("Linux", { file }, { root })
        val target = Files.createDirectories(root.resolve("autostart")).resolve("ozero.desktop")
        val original = Files.writeString(root.resolve("other.desktop"), "X-Ozero-Managed=true")
        Files.createSymbolicLink(target, original)
        assertFalse(manager.isEnabled())
        assertThrows(java.io.IOException::class.java) { manager.enable() }
        assertThrows(java.io.IOException::class.java) { manager.disable() }
        assertEquals(original, Files.readSymbolicLink(target))
        assertEquals("X-Ozero-Managed=true", Files.readString(original))
        Files.setPosixFilePermissions(file, setOf(PosixFilePermission.OWNER_READ))
        Files.move(file, root.resolve("Ozero.exe"))
        assertEquals(null, DesktopAutoStartManager.defaultPackagedLauncher("Windows", root.resolve("runtime")))
    }

    private fun withLauncher(block: (Path, Path) -> Unit) {
        val root = Files.createTempDirectory("ozero-auto-start-")
        val launcher = root.resolve("Ozero VPN")
        try {
            Files.writeString(launcher, "launcher")
            if (System.getProperty("os.name").startsWith("Linux", ignoreCase = true)) {
                Files.setPosixFilePermissions(
                    launcher,
                    setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_EXECUTE),
                )
            }
            block(root, launcher)
        } finally {
            Files.walk(root).use { paths ->
                paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)
            }
        }
    }

    private class RecordingWindowsRunRegistry : WindowsRunRegistry {
        val values = mutableMapOf<String, String>()
        override fun put(name: String, command: String) {
            values[name] = command
        }
        override fun remove(name: String) {
            values.remove(name)
        }
        override fun contains(name: String): Boolean = name in values
    }
}
