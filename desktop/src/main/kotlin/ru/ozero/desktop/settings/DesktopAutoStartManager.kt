package ru.ozero.desktop.settings

import com.sun.jna.platform.win32.Advapi32Util
import com.sun.jna.platform.win32.WinReg
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption

internal interface WindowsRunRegistry {
    fun put(name: String, command: String)
    fun remove(name: String)
    fun contains(name: String): Boolean
}

internal class JnaWindowsRunRegistry : WindowsRunRegistry {
    override fun put(name: String, command: String) {
        Advapi32Util.registryCreateKey(WinReg.HKEY_CURRENT_USER, RUN_KEY)
        Advapi32Util.registrySetStringValue(WinReg.HKEY_CURRENT_USER, RUN_KEY, name, command)
    }

    override fun remove(name: String) {
        if (contains(name)) Advapi32Util.registryDeleteValue(WinReg.HKEY_CURRENT_USER, RUN_KEY, name)
    }

    override fun contains(name: String): Boolean =
        Advapi32Util.registryValueExists(WinReg.HKEY_CURRENT_USER, RUN_KEY, name)

    private companion object {
        const val RUN_KEY = "Software\\Microsoft\\Windows\\CurrentVersion\\Run"
    }
}

internal class DesktopAutoStartManager(
    private val osName: String = System.getProperty("os.name").orEmpty(),
    private val launcherProvider: () -> Path? = { defaultPackagedLauncher(osName) },
    private val configHomeProvider: () -> Path = { defaultXdgConfigHome() },
    private val windowsRunRegistry: WindowsRunRegistry = JnaWindowsRunRegistry(),
) {
    fun availabilityError(): String? = when {
        isWindows() || isLinux() -> if (launcherProvider()?.let(::isExecutable) == true) null else PACKAGED_APP_REQUIRED
        else -> UNSUPPORTED_PLATFORM
    }

    fun enable() {
        availabilityError()?.let { throw IOException(it) }
        val executable = requireNotNull(launcherProvider()).toAbsolutePath().normalize()
        if (isWindows()) {
            windowsRunRegistry.put(APP_VALUE_NAME, "${quoteWindows(executable)}")
        } else {
            writeXdgDesktopEntry(executable)
        }
    }

    fun disable() {
        when {
            isWindows() -> windowsRunRegistry.remove(APP_VALUE_NAME)
            isLinux() -> removeXdgDesktopEntry()
            else -> throw IOException(UNSUPPORTED_PLATFORM)
        }
    }

    fun isEnabled(): Boolean = when {
        isWindows() -> windowsRunRegistry.contains(APP_VALUE_NAME)
        isLinux() -> {
            val file = xdgDesktopEntryPath()
            Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) && Files.readString(file).contains(MANAGED_MARKER)
        }
        else -> false
    }

    private fun writeXdgDesktopEntry(executable: Path) {
        val directory = configHomeProvider().resolve("autostart")
        Files.createDirectories(directory)
        val target = directory.resolve(DESKTOP_FILE_NAME)
        if (Files.isSymbolicLink(target) ||
            (Files.exists(target, LinkOption.NOFOLLOW_LINKS) && !Files.readString(target).contains(MANAGED_MARKER))
        ) {
            throw IOException("An unmanaged XDG autostart entry already exists for Ozero.")
        }
        val content = buildString {
            appendLine("[Desktop Entry]")
            appendLine("Type=Application")
            appendLine("Version=1.0")
            appendLine("Name=Ozero VPN")
            appendLine("Exec=${quoteDesktopExec(executable)}")
            appendLine("X-GNOME-Autostart-enabled=true")
            appendLine(MANAGED_MARKER)
        }
        val temporary = Files.createTempFile(directory, ".ozero-autostart-", ".tmp")
        try {
            Files.writeString(temporary, content)
            try {
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    private fun removeXdgDesktopEntry() {
        val target = xdgDesktopEntryPath()
        if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) return
        if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS) ||
            !Files.readString(target).contains(MANAGED_MARKER)
        ) {
            throw IOException("The XDG autostart entry for Ozero is not managed by this application.")
        }
        Files.delete(target)
    }

    private fun xdgDesktopEntryPath(): Path = configHomeProvider().resolve("autostart").resolve(DESKTOP_FILE_NAME)

    private fun isWindows(): Boolean = osName.startsWith("Windows", ignoreCase = true)

    private fun isLinux(): Boolean = osName.startsWith("Linux", ignoreCase = true)

    private fun quoteWindows(path: Path): String = "\"${path.toString().replace("\"", "\\\"")}\""

    private fun quoteDesktopExec(path: Path): String {
        // The desktop-entry string parser runs before Exec quoting and field-code expansion.
        val argument = path.toString()
            .replace("%", "%%")
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("$", "\\$")
            .replace("`", "\\`")
        val entryValue = argument.replace("\\", "\\\\")
            .replace("\n", "\\n")
            .replace("\r", "\\r")
            .replace("\t", "\\t")
        return "\"$entryValue\""
    }

    private fun isExecutable(path: Path): Boolean =
        Files.isRegularFile(path) && Files.isExecutable(path)

    internal companion object {
        fun defaultPackagedLauncher(
            osName: String,
            runtimeHome: Path = Path.of(System.getProperty("java.home")).toAbsolutePath().normalize(),
        ): Path? {
            // jpackage places the Windows launcher beside runtime/ and the Linux one in bin/ beside lib/.
            val parent = runtimeHome.parent ?: return null
            val candidate = when {
                osName.startsWith("Windows", ignoreCase = true) -> parent.resolve(WINDOWS_LAUNCHER)
                osName.startsWith("Linux", ignoreCase = true) -> parent.parent?.resolve("bin")?.resolve(LINUX_LAUNCHER)
                else -> null
            } ?: return null
            return candidate.takeIf { Files.isRegularFile(it) && Files.isExecutable(it) }
        }

        fun defaultXdgConfigHome(): Path = DesktopPaths.current.configHome

        const val APP_VALUE_NAME = "Ozero VPN"
        const val DESKTOP_FILE_NAME = "ozero.desktop"
        const val MANAGED_MARKER = "X-Ozero-Managed=true"
        const val WINDOWS_LAUNCHER = "Ozero.exe"
        const val LINUX_LAUNCHER = "Ozero"
        const val PACKAGED_APP_REQUIRED = "Для запуска при входе установите пакет Ozero для Windows или Linux."
        const val UNSUPPORTED_PLATFORM = "Запуск при входе поддерживается только в Windows и Linux."
    }
}
