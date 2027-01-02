package ru.ozero.desktop

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertSame
import ru.ozero.desktop.settings.DesktopAutoStartManager
import ru.ozero.desktop.settings.WindowsRunRegistry

internal class DesktopTestRunRegistry : WindowsRunRegistry {
    val commands = mutableMapOf<String, String>()
    var unavailable = false

    override fun put(name: String, command: String) {
        if (unavailable) throw IOException()
        commands[name] = command
    }

    override fun remove(name: String) {
        commands.remove(name)
    }

    override fun contains(name: String) = name in commands
    override fun get(name: String): String? = commands[name]
}

internal fun DesktopAppState.installTestRegistry(registry: WindowsRunRegistry, home: Path) {
    val launcher = Files.createFile(home.resolve("Ozero VPN.exe"))
    launcher.toFile().setExecutable(true, true)
    val manager = DesktopAutoStartManager(
        osName = "Windows",
        launcherProvider = { launcher },
        windowsRunRegistry = registry,
    )
    val field = DesktopAppState::class.java.getDeclaredField("autoStartManager")
    field.isAccessible = true
    field.set(this, manager)
    assertSame(manager, autoStartManager)
}
