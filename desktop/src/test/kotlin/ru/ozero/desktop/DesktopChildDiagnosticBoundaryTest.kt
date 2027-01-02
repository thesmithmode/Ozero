package ru.ozero.desktop

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.WindowsChildLaunchDiagnostic.ChildKind
import ru.ozero.desktop.WindowsChildLaunchDiagnostic.Stage

class DesktopChildDiagnosticBoundaryTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `invalid working directory prevents launch even when executable exists`() {
        val binary = Path.of(System.getProperty("java.home"), "bin")
        val java = listOf(binary.resolve("java"), binary.resolve("java.exe")).first(Files::isRegularFile)
        val missing = directory.resolve("absent")
        val states = WindowsChildLaunchDiagnostic.probe(java, missing, missing)
        assertFalse(states.getValue(Stage.PROFILE_READABLE))
        assertFalse(states.getValue(Stage.CWD_READABLE))
        assertTrue(states.getValue(Stage.CHILD_AVAILABLE))
        assertFalse(states.getValue(Stage.ATTEMPTED))
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `silent unsuccessful child is distinguished from a launch failure`() {
        val child = Files.writeString(directory.resolve("child"), "#!/bin/sh\nexit 7\n")
        Files.setPosixFilePermissions(child, setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_EXECUTE))
        val states = WindowsChildLaunchDiagnostic.probe(child, directory, directory)
        assertTrue(states.getValue(Stage.STARTED))
        assertTrue(states.getValue(Stage.EXITED))
        assertTrue(states.getValue(Stage.CLEANUP_VERIFIED))
        assertFalse(states.getValue(Stage.EXIT_OK))
        assertFalse(states.getValue(Stage.OUTPUT_PRESENT))
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `Windows fallback records an ordinary successful command child without a Java launcher`() {
        val cmd = Path.of(System.getenv("SystemRoot"), "System32", "cmd.exe")
        val states = WindowsChildLaunchDiagnostic.probe(cmd, directory, directory, ChildKind.WINDOWS_ECHO)
        assertTrue(states.getValue(Stage.FALLBACK_SELECTED))
        assertFalse(states.getValue(Stage.JAVA_AVAILABLE))
        assertTrue(states.getValue(Stage.STARTED))
        assertTrue(states.getValue(Stage.OUTPUT_PRESENT))
        assertTrue(states.getValue(Stage.EXIT_OK))
        assertTrue(states.getValue(Stage.CLEANUP_VERIFIED))
    }
}
