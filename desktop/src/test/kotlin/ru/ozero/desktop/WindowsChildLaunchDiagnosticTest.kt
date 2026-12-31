package ru.ozero.desktop

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WindowsChildLaunchDiagnosticTest {
    @Test
    fun `ordinary local Java child exits with bounded and content-free diagnostics`() {
        val runtime = Path.of(System.getProperty("java.home"), "bin")
        val java = listOf(runtime.resolve("java"), runtime.resolve("java.exe")).first { Files.isRegularFile(it) }
        val directory = Path.of(System.getProperty("user.dir"))
        val states = WindowsChildLaunchDiagnostic.probe(java, directory, Path.of(System.getProperty("user.home")))
        val required = setOf(
            WindowsChildLaunchDiagnostic.Stage.CWD_READABLE,
            WindowsChildLaunchDiagnostic.Stage.JAVA_AVAILABLE,
            WindowsChildLaunchDiagnostic.Stage.CHILD_AVAILABLE,
            WindowsChildLaunchDiagnostic.Stage.ATTEMPTED,
            WindowsChildLaunchDiagnostic.Stage.STARTED,
            WindowsChildLaunchDiagnostic.Stage.EXITED,
            WindowsChildLaunchDiagnostic.Stage.EXIT_OK,
            WindowsChildLaunchDiagnostic.Stage.CLEANUP_VERIFIED,
        )
        required.forEach { assertTrue(states.getValue(it), it.label) }
        val markers = WindowsChildLaunchDiagnostic.markers(states)
        assertEquals(WindowsChildLaunchDiagnostic.Stage.entries.size, markers.size)
        assertTrue(markers.all { it.matches(Regex("package:direct-child-probe-[a-z-]+-(true|false)")) })
    }

    @Test
    fun `unavailable benign child is not attempted and diagnostic records no exit`() {
        val directory = Files.createTempDirectory("child-probe-test")
        try {
            val states = WindowsChildLaunchDiagnostic.probe(directory.resolve("missing"), directory, directory)
            assertTrue(states.getValue(WindowsChildLaunchDiagnostic.Stage.CWD_READABLE))
            assertFalse(states.getValue(WindowsChildLaunchDiagnostic.Stage.JAVA_AVAILABLE))
            assertFalse(states.getValue(WindowsChildLaunchDiagnostic.Stage.ATTEMPTED))
            assertFalse(states.getValue(WindowsChildLaunchDiagnostic.Stage.STARTED))
            assertFalse(states.getValue(WindowsChildLaunchDiagnostic.Stage.EXITED))
        } finally {
            Files.deleteIfExists(directory)
        }
    }

    @Test
    fun `readable invalid child reports failed start without a fabricated exit`() {
        val directory = Files.createTempDirectory("child-probe-invalid")
        val invalid = Files.createFile(directory.resolve("invalid.exe"))
        try {
            val states = WindowsChildLaunchDiagnostic.probe(invalid, directory, directory)
            assertTrue(states.getValue(WindowsChildLaunchDiagnostic.Stage.CHILD_AVAILABLE))
            assertTrue(states.getValue(WindowsChildLaunchDiagnostic.Stage.ATTEMPTED))
            assertFalse(states.getValue(WindowsChildLaunchDiagnostic.Stage.STARTED))
            assertFalse(states.getValue(WindowsChildLaunchDiagnostic.Stage.EXITED))
        } finally {
            Files.deleteIfExists(invalid)
            Files.deleteIfExists(directory)
        }
    }
}
