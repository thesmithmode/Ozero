package ru.ozero.desktop.settings

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir

class DesktopAutoStartLifecycleTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `unsupported platforms report disabled and never try to edit login settings`() {
        val manager = DesktopAutoStartManager(
            osName = "Other",
            launcherProvider = { error("Unexpected launcher lookup") },
            configHomeProvider = { error("Unexpected settings lookup") },
        )
        assertFalse(manager.isEnabled())
        val failure = assertThrows(IOException::class.java) { manager.disable() }
        assertEquals(manager.availabilityError(), failure.message)
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `repeated enable updates only managed entries and recognizes manual replacement`() {
        val executable = Path.of("/bin/sh").toRealPath()
        val manager = DesktopAutoStartManager("Linux", { executable }, { root })
        val entry = root.resolve("autostart/ozero.desktop")
        manager.enable()
        val initial = Files.readString(entry)
        manager.enable()
        assertTrue(manager.isEnabled())
        assertEquals(initial, Files.readString(entry))
        Files.writeString(entry, "[Desktop Entry]\nName=User entry")
        assertFalse(manager.isEnabled())
        assertThrows(IOException::class.java) { manager.enable() }
        assertEquals("[Desktop Entry]\nName=User entry", Files.readString(entry))
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `a vanished package between availability and enable leaves no autostart entry`() {
        var requests = 0
        val manager = DesktopAutoStartManager(
            osName = "Linux",
            launcherProvider = { if (++requests == 1) Path.of("/bin/sh") else null },
            configHomeProvider = { root },
        )
        assertThrows(IllegalArgumentException::class.java) { manager.enable() }
        assertEquals(2, requests)
        assertFalse(Files.exists(root.resolve("autostart")))
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `empty process command and interrupted parent-bound launch never start a child`() {
        assertThrows(IllegalArgumentException::class.java) { parentBoundCommand(emptyList()) }
        val marker = root.resolve("ran")
        val builder = ProcessBuilder(parentBoundCommand(listOf("/usr/bin/touch", marker.toString())))
        try {
            Thread.currentThread().interrupt()
            assertThrows(InterruptedException::class.java) { startParentBoundProcess(builder) }
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
        assertFalse(Files.exists(marker))
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `only the exact parent-bound prefix delegates launch to the worker`() {
        val missing = root.resolve("unavailable").toFile()
        val prefix = "/usr/bin/setpriv"
        val commands = listOf(
            listOf("/bin/true"),
            listOf("/bin/true", "--pdeathsig=TERM", "--"),
            listOf(prefix, "--version", "--"),
            listOf(prefix, "--pdeathsig=TERM", "missing-separator"),
        )
        commands.forEach { command ->
            val failure = assertThrows(IOException::class.java) {
                startParentBoundProcess(ProcessBuilder(command).directory(missing))
            }
            assertFalse(failure.stackTrace.any { it.methodName == "launchLoop" })
        }
        val failure = assertThrows(IOException::class.java) {
            startParentBoundProcess(ProcessBuilder(parentBoundCommand(listOf("/bin/true"))).directory(missing))
        }
        assertTrue(failure.stackTrace.any { it.methodName == "launchLoop" })
    }
}
