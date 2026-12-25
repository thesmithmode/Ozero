package ru.ozero.desktop.settings

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFilePermission
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DesktopAutoStartManagerTest {
    @Test
    @org.junit.jupiter.api.condition.EnabledOnOs(org.junit.jupiter.api.condition.OS.LINUX)
    fun `invalid XDG executable path is preserved as a custom command`() = withLauncher { root, launcher ->
        val manager = DesktopAutoStartManager("Linux", { launcher }, { root })
        manager.enable()
        val entry = root.resolve("autostart/ozero.desktop")
        assertTrue("Icon=ozero-Ozero" in Files.readAllLines(entry))
        assertTrue("StartupWMClass=ru-ozero-desktop-MainKt" in Files.readAllLines(entry))
        val original = Files.readString(entry).replace(
            Regex("(?m)^Exec=.*$"),
            "Exec=\"/invalid\u0000/Ozero\"",
        )
        Files.writeString(entry, original)
        assertFalse(manager.isRegisteredForCurrentLauncher())
        manager.enable()
        assertEquals(original, Files.readString(entry))
    }

    @Test
    fun `registration cannot match without an executable launcher`() = withLauncher { root, _ ->
        val registry = RecordingWindowsRunRegistry()
        registry.values["Ozero VPN"] = "\"C:\\old\\Ozero.exe\""
        val windows = DesktopAutoStartManager("Windows", { null }, windowsRunRegistry = registry)
        val linux = DesktopAutoStartManager("Linux", { root }, { root })
        val unsupported = DesktopAutoStartManager("Other", { root })

        assertFalse(windows.isRegisteredForCurrentLauncher())
        assertFalse(linux.isRegisteredForCurrentLauncher())
        assertFalse(unsupported.isRegisteredForCurrentLauncher())
        assertThrows(java.io.IOException::class.java) { windows.enable() }
        assertEquals(0, registry.writes)
    }

    @Test
    fun `Windows replaces only absolute unmodified Ozero commands`() = withLauncher { _, launcher ->
        val registry = RecordingWindowsRunRegistry()
        val manager = DesktopAutoStartManager("Windows", { launcher }, windowsRunRegistry = registry)
        for (old in listOf("\"C:\\old\\Ozero.exe\"", "\"\\\\server\\share\\Ozero.exe\"")) {
            registry.values["Ozero VPN"] = old
            assertFalse(manager.isRegisteredForCurrentLauncher())
            manager.enable()
            assertEquals("\"$launcher\"", registry.values["Ozero VPN"])
            assertTrue(manager.isRegisteredForCurrentLauncher())
        }
        val writes = registry.writes
        for (custom in listOf(
            "\"C:\\old\\Other.exe\"",
            "\"Ozero.exe\"",
            "\"C:\\old\\Ozero.exe\" --option",
            "\"C:\\old\\Ozero.exe\" \"C:\\other\\Ozero.exe\"",
            "C:\\old\\Ozero.exe",
        )) {
            registry.values["Ozero VPN"] = custom
            assertFalse(manager.isRegisteredForCurrentLauncher())
            manager.enable()
            assertEquals(custom, registry.values["Ozero VPN"])
        }
        assertEquals(writes, registry.writes)
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledOnOs(org.junit.jupiter.api.condition.OS.LINUX)
    fun `XDG launch restrictions are repaired while comments and other sections are ignored`() =
        withLauncher { root, launcher ->
            val manager = DesktopAutoStartManager("Linux", { launcher }, { root })
            manager.enable()
            val entry = root.resolve("autostart/ozero.desktop")
            val original = Files.readString(entry)
            for (restriction in listOf(
                "Type=Link",
                "Hidden=true",
                "X-GNOME-Autostart-enabled=false",
                "DBusActivatable=true",
                "OnlyShowIn=Other;",
                "NotShowIn=Other;",
                "TryExec=/missing",
            )) {
                val restricted = original.replace(Regex("(?m)^${restriction.substringBefore('=')}=.*$"), "")
                Files.writeString(entry, restricted + "$restriction\n")
                assertFalse(manager.isRegisteredForCurrentLauncher())
                manager.enable()
                assertEquals(original, Files.readString(entry))
            }
            val comments = original + "# Exec=ignored\n[Desktop Action More]\nExec=ignored\n"
            Files.writeString(entry, comments)
            assertTrue(manager.isRegisteredForCurrentLauncher())
            manager.enable()
            assertEquals(comments, Files.readString(entry))
        }

    @Test
    @org.junit.jupiter.api.condition.EnabledOnOs(org.junit.jupiter.api.condition.OS.LINUX)
    fun `ambiguous or malformed XDG entries are preserved`() = withLauncher { root, launcher ->
        val manager = DesktopAutoStartManager("Linux", { launcher }, { root })
        manager.enable()
        val entry = root.resolve("autostart/ozero.desktop")
        val original = Files.readString(entry)
        for (suffix in listOf("Exec=/other/Ozero\n", "invalid line\n", "=missing-key\n")) {
            val malformed = original + suffix
            Files.writeString(entry, malformed)
            assertFalse(manager.isRegisteredForCurrentLauncher())
            manager.enable()
            assertEquals(malformed, Files.readString(entry))
        }
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledOnOs(org.junit.jupiter.api.condition.OS.LINUX)
    fun `saved autostart notice respects external disable but explicit enable repairs registration`() =
        withLauncher { root, launcher ->
            val manager = DesktopAutoStartManager("Linux", { launcher }, { root })
            manager.enableVerified()
            val entry = root.resolve("autostart/ozero.desktop")
            val original = Files.readString(entry)
            val disabled = original + "Hidden=true\n"
            Files.writeString(entry, disabled)
            assertEquals(DesktopAutoStartManager.REGISTRATION_MISMATCH, manager.checkSavedRegistrationAtLaunch())
            assertEquals(disabled, Files.readString(entry))
            manager.enableVerified()
            assertEquals(original, Files.readString(entry))
            val custom = original + "Exec=/other/Ozero --custom\n"
            Files.writeString(entry, custom)
            assertThrows(java.io.IOException::class.java) { manager.enableVerified() }
            assertEquals(custom, Files.readString(entry))
        }

    @Test
    @org.junit.jupiter.api.condition.EnabledOnOs(org.junit.jupiter.api.condition.OS.LINUX)
    fun `Linux enable repairs moved and disabled managed entries and leaves matching entries untouched`() =
        withLauncher { root, launcher ->
            val oldDirectory = Files.createDirectory(root.resolve("old % \$ \" \\ `"))
            var current = Files.move(launcher, oldDirectory.resolve("Ozero"))
            val manager = DesktopAutoStartManager("Linux", { current }, { root })
            val entry = root.resolve("autostart/ozero.desktop")
            manager.enable()
            val original = Files.readString(entry)
            current = Files.move(current, root.resolve("Ozero"))
            assertFalse(manager.isRegisteredForCurrentLauncher())
            manager.enable()
            val moved = Files.readString(entry)
            assertTrue(moved.contains("Exec=\"$current\""))
            assertTrue(manager.isRegisteredForCurrentLauncher())
            Files.setLastModifiedTime(entry, FileTime.fromMillis(1_000_000))
            val modified = Files.getLastModifiedTime(entry)
            manager.enable()
            assertEquals(modified, Files.getLastModifiedTime(entry))
            Files.writeString(entry, moved + "Hidden=true\n")
            assertFalse(manager.isRegisteredForCurrentLauncher())
            manager.enable()
            assertEquals(moved, Files.readString(entry))
            Files.writeString(entry, moved.replace("X-GNOME-Autostart-enabled=true", "X-GNOME-Autostart-enabled=false"))
            assertFalse(manager.isRegisteredForCurrentLauncher())
            manager.enable()
            assertEquals(moved, Files.readString(entry))
            assertFalse(original == moved)
        }

    @Test
    fun `Windows enable replaces a stale command once`() = withLauncher { root, launcher ->
        val registry = RecordingWindowsRunRegistry()
        val manager = DesktopAutoStartManager("Windows", { launcher }, windowsRunRegistry = registry)
        registry.values["Ozero VPN"] = "\"${root.resolve("old/Ozero.exe")}\""
        registry.values["Other"] = "untouched"
        assertFalse(manager.isRegisteredForCurrentLauncher())
        manager.enable()
        assertEquals("\"$launcher\"", registry.values["Ozero VPN"])
        assertTrue(manager.isRegisteredForCurrentLauncher())
        manager.enable()
        assertEquals(1, registry.writes)
        assertEquals("untouched", registry.values["Other"])
    }

    @Test
    fun `custom login commands remain unchanged on enable`() = withLauncher { root, launcher ->
        val registry = RecordingWindowsRunRegistry()
        val custom = "\"$launcher\" --custom"
        registry.values["Ozero VPN"] = custom
        val windows = DesktopAutoStartManager("Windows", { launcher }, windowsRunRegistry = registry)
        windows.enable()
        assertEquals(custom, registry.values["Ozero VPN"])
        assertEquals(0, registry.writes)

        val linux = DesktopAutoStartManager("Linux", { launcher }, { root })
        linux.enable()
        val entry = root.resolve("autostart/ozero.desktop")
        val modified = Files.readString(entry).replace("Exec=", "Exec=custom ")
        Files.writeString(entry, modified)
        linux.enable()
        assertEquals(modified, Files.readString(entry))
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledOnOs(org.junit.jupiter.api.condition.OS.LINUX)
    fun `XDG commands with additional arguments or unescaped characters remain unchanged`() =
        withLauncher { root, launcher ->
            val manager = DesktopAutoStartManager("Linux", { launcher }, { root })
            manager.enable()
            val entry = root.resolve("autostart/ozero.desktop")
            val original = Files.readString(entry)
            for (command in listOf(
                "\"/old/Ozero\" --argument",
                "\"/old/Ozero\" \"/other/Ozero\"",
                "\"/old/\$value/Ozero\"",
            )) {
                val custom = Regex("(?m)^Exec=.*$").replace(original) { "Exec=$command" }
                Files.writeString(entry, custom)
                manager.enable()
                assertEquals(custom, Files.readString(entry))
            }
        }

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
    fun `mentioning the marker does not make a custom startup entry owned by Ozero`() = withLauncher { root, launcher ->
        val directory = root.resolve("autostart")
        Files.createDirectories(directory)
        val entry = directory.resolve("ozero.desktop")
        val marker = DesktopAutoStartManager.MANAGED_MARKER
        val manager = DesktopAutoStartManager("Linux", { launcher }, { root })
        for (custom in listOf("# $marker", "Comment=$marker", "${marker}ish", "[Desktop Action More]\n$marker")) {
            val original = "[Desktop Entry]\nName=User entry\n$custom\n"
            Files.writeString(entry, original)
            assertFalse(manager.isEnabled())
            assertThrows(java.io.IOException::class.java) { manager.enable() }
            assertThrows(java.io.IOException::class.java) { manager.disable() }
            assertEquals(original, Files.readString(entry))
        }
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
    fun `Windows disable preserves custom startup and removes known entries`() = withLauncher { _, launcher ->
        val registry = RecordingWindowsRunRegistry()
        val manager = DesktopAutoStartManager("Windows", { launcher }, windowsRunRegistry = registry)
        registry.values["Other app"] = "unrelated"
        for (custom in listOf(
            "\"C:\\example\\Other.exe\"",
            "\"Ozero.exe\"",
            "\"C:\\example\\Ozero.exe\" --custom",
            "\"C:\\example\\Ozero.exe\" \"C:\\example\\Other.exe\"",
            "C:\\example\\Ozero.exe",
        )) {
            registry.values["Ozero VPN"] = custom
            assertThrows(java.io.IOException::class.java) { manager.disable() }
            assertEquals(custom, registry.values["Ozero VPN"])
            assertEquals(0, registry.removals)
        }
        for (owned in listOf("\"C:\\example\\Ozero.exe\"", "\"$launcher\"")) {
            registry.values["Ozero VPN"] = owned
            manager.disable()
            assertFalse(registry.contains("Ozero VPN"))
        }
        assertEquals(2, registry.removals)
        manager.disable()
        assertEquals(2, registry.removals)
        assertEquals("unrelated", registry.values["Other app"])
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
        var writes = 0
        var removals = 0
        override fun put(name: String, command: String) {
            values[name] = command
            writes++
        }
        override fun remove(name: String) {
            values.remove(name)
            removals++
        }
        override fun contains(name: String): Boolean = name in values
        override fun get(name: String): String? = values[name]
    }
}
