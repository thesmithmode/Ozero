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
    fun get(name: String): String?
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

    override fun get(name: String): String? =
        if (contains(name)) Advapi32Util.registryGetStringValue(WinReg.HKEY_CURRENT_USER, RUN_KEY, name) else null

    private companion object {
        const val RUN_KEY = "Software\\Microsoft\\Windows\\CurrentVersion\\Run"
    }
}

internal class DesktopAutoStartManager(
    private val osName: String = System.getProperty("os.name").orEmpty(),
    internal val launcherProvider: () -> Path? = { defaultPackagedLauncher(osName) },
    private val configHomeProvider: () -> Path = { defaultXdgConfigHome() },
    internal val windowsRunRegistry: WindowsRunRegistry = JnaWindowsRunRegistry(),
) {
    fun availabilityError(): String? = when {
        isWindows() || isLinux() -> if (launcherProvider()?.let(::isExecutable) == true) null else PACKAGED_APP_REQUIRED
        else -> UNSUPPORTED_PLATFORM
    }

    fun enable() {
        availabilityError()?.let { throw IOException(it) }
        val executable = requireNotNull(launcherProvider()).toAbsolutePath().normalize()
        if (isRegisteredFor(executable)) return
        if (isWindows()) {
            val existing = windowsRunRegistry.get(APP_VALUE_NAME)
            if (existing != null && !isGeneratedWindowsCommand(existing)) return
            windowsRunRegistry.put(APP_VALUE_NAME, "${quoteWindows(executable)}")
        } else {
            val target = xdgDesktopEntryPath()
            if (isManagedXdgEntry(target)) {
                val existing = xdgValues(target)?.get("Exec")
                if (existing != quoteDesktopExec(executable) && !isGeneratedXdgCommand(existing)) return
            }
            writeXdgDesktopEntry(executable)
        }
    }

    fun disable() {
        when {
            isWindows() -> {
                val existing = windowsRunRegistry.get(APP_VALUE_NAME) ?: return
                val current = launcherProvider()?.toAbsolutePath()?.normalize()?.let(::quoteWindows)
                if (existing != current && !isGeneratedWindowsCommand(existing)) {
                    throw IOException(WINDOWS_UNMANAGED)
                }
                windowsRunRegistry.remove(APP_VALUE_NAME)
            }
            isLinux() -> removeXdgDesktopEntry()
            else -> throw IOException(UNSUPPORTED_PLATFORM)
        }
    }

    fun isEnabled(): Boolean = when {
        isWindows() -> windowsRunRegistry.contains(APP_VALUE_NAME)
        isLinux() -> isManagedXdgEntry(xdgDesktopEntryPath())
        else -> false
    }

    fun isRegisteredForCurrentLauncher(): Boolean {
        if (!isWindows() && !isLinux()) return false
        val executable = launcherProvider()?.takeIf(::isExecutable)?.toAbsolutePath()?.normalize() ?: return false
        return isRegisteredFor(executable)
    }

    private fun isRegisteredFor(executable: Path): Boolean = when {
        isWindows() -> windowsRunRegistry.get(APP_VALUE_NAME) == quoteWindows(executable)
        isLinux() -> matchesXdgLauncher(xdgDesktopEntryPath(), executable)
        else -> false
    }

    private fun matchesXdgLauncher(path: Path, executable: Path): Boolean {
        if (!isManagedXdgEntry(path)) return false
        val values = xdgValues(path) ?: return false
        return values["Type"] == "Application" &&
            values["Exec"] == quoteDesktopExec(executable) &&
            values["Hidden"] in listOf(null, "false") &&
            values["X-GNOME-Autostart-enabled"] in listOf(null, "true") &&
            values["DBusActivatable"] in listOf(null, "false") &&
            listOf("OnlyShowIn", "NotShowIn", "TryExec").none(values::containsKey)
    }

    private fun xdgValues(path: Path): Map<String, String>? {
        val values = mutableMapOf<String, String>()
        var inDesktopEntry = false
        for (raw in Files.readAllLines(path)) {
            val line = raw.trim()
            if (line.startsWith("[") && line.endsWith("]")) {
                inDesktopEntry = line == "[Desktop Entry]"
            } else if (inDesktopEntry && line.isNotEmpty() && !line.startsWith("#")) {
                val separator = line.indexOf('=')
                if (separator <= 0) return null
                val key = line.substring(0, separator).trim()
                if (values.put(key, line.substring(separator + 1).trim()) != null) return null
            }
        }
        return values
    }

    internal fun isGeneratedWindowsCommand(command: String): Boolean {
        if (command.length < 3 || command.first() != '"' || command.last() != '"') return false
        val path = command.substring(1, command.length - 1)
        if ('"' in path) return false
        val rooted = path.startsWith("/") || path.startsWith("\\\\")
        val driveAbsolute = path.length >= 3 && path[0].isLetter() && path[1] == ':' && path[2] in "/\\"
        val filename = path.substringAfterLast('/').substringAfterLast('\\')
        return (rooted || driveAbsolute) && filename.equals(WINDOWS_LAUNCHER, true)
    }

    private fun isGeneratedXdgCommand(command: String?): Boolean {
        if (command == null || !command.startsWith("\"/") || !command.endsWith("/Ozero\"")) return false
        val decoded = decodeDesktopExec(command.substring(1, command.length - 1))
        val path = runCatching { Path.of(decoded) }.getOrNull() ?: return false
        // Re-encoding rejects extra arguments, unescaped characters and noncanonical escapes.
        return path.isAbsolute && path.fileName?.toString() == LINUX_LAUNCHER && quoteDesktopExec(path) == command
    }

    private fun writeXdgDesktopEntry(executable: Path) {
        val directory = configHomeProvider().resolve("autostart")
        Files.createDirectories(directory)
        val target = directory.resolve(DESKTOP_FILE_NAME)
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS) && !isManagedXdgEntry(target)) {
            throw IOException(XDG_EXISTS)
        }
        val content = buildString {
            appendLine("[Desktop Entry]")
            appendLine("Type=Application")
            appendLine("Version=1.0")
            appendLine("Name=Ozero VPN")
            appendLine("Icon=ozero-Ozero")
            appendLine("StartupWMClass=ru-ozero-desktop-MainKt")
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
        if (!isManagedXdgEntry(target)) {
            throw IOException(XDG_UNMANAGED)
        }
        Files.delete(target)
    }

    internal fun isManagedXdgEntry(path: Path): Boolean {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return false
        return Files.newBufferedReader(path).useLines { lines ->
            var inDesktopEntry = false
            lines.any { raw ->
                val line = raw.trim()
                if (line.startsWith("[") && line.endsWith("]")) inDesktopEntry = line == "[Desktop Entry]"
                inDesktopEntry && line == MANAGED_MARKER
            }
        }
    }

    internal fun xdgDesktopEntryPath(): Path = configHomeProvider().resolve("autostart").resolve(DESKTOP_FILE_NAME)

    internal fun isWindows(): Boolean = osName.startsWith("Windows", ignoreCase = true)

    internal fun isLinux(): Boolean = osName.startsWith("Linux", ignoreCase = true)

    internal fun quoteWindows(path: Path): String = "\"${path.toString().replace("\"", "\\\"")}\""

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
        const val REGISTRATION_MISMATCH = "Запуск при входе не зарегистрирован для текущего Ozero. " +
            "Проверьте системные настройки автозапуска."
        const val PACKAGED_APP_REQUIRED = "Для запуска при входе установите пакет Ozero для Windows или Linux."
        const val UNSUPPORTED_PLATFORM = "Запуск при входе поддерживается только в Windows и Linux."
        const val WINDOWS_UNMANAGED = "The Windows Run entry for Ozero is not managed by this application."
        const val XDG_EXISTS = "An unmanaged XDG autostart entry already exists for Ozero."
        const val XDG_UNMANAGED = "The XDG autostart entry for Ozero is not managed by this application."
        const val ENTRY_CHANGED = "Запись автозапуска Ozero изменилась. Она не была удалена."
        const val RECOVERY_CHANGED = "Запись автозапуска Ozero изменилась. Она не была удалена автоматически."
        const val INTENT_CHANGED = "Намерение отключить автозапуск изменилось."
    }
}

private fun decodeDesktopExec(value: String): String {
    val entry = Regex("""\\([\\nrt])""").replace(value) { match ->
        when (val char = match.groupValues[1].single()) {
            'n' -> '\n'
            'r' -> '\r'
            't' -> '\t'
            else -> char.toString()
        }.toString()
    }
    return Regex("""\\(["\\${'$'}`])|%%""").replace(entry) { match ->
        match.groups[1]?.value ?: "%"
    }
}
