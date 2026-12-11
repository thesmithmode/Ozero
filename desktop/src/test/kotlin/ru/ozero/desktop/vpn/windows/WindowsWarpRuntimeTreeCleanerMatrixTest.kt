package ru.ozero.desktop.vpn.windows

import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class WindowsWarpRuntimeTreeCleanerMatrixTest {
    @TempDir
    lateinit var tempDirectory: Path

    @Test
    fun `runtime tree is deleted deepest first and service state is revalidated for every entry`() {
        val runtimeRoot = tempDirectory.resolve("WarpRuntime")
        val tunnelDirectory = runtimeRoot.resolve("ozero123456789")
        val nestedDirectory = tunnelDirectory.resolve("nested")
        val runtimeFile = nestedDirectory.resolve("tunnel.conf.dpapi")
        Files.createDirectories(nestedDirectory)
        Files.writeString(runtimeFile, "encrypted")
        val deletions = mutableListOf<Path>()
        var registrationChecks = 0

        WindowsWarpRuntimeTreeCleaner(
            runtimeRoot = runtimeRoot,
            tunnelDirectory = tunnelDirectory,
            assertTunnelUnregistered = { registrationChecks++ },
            requireSecureDirectory = { error("The injected inspector should avoid Win32 filesystem calls") },
            inspectOverride = { path ->
                val directory = Files.isDirectory(path)
                WindowsWarpRuntimeDeleteTarget(
                    role = WindowsWarpRuntimeFileDeletion.role(path.fileName.toString(), directory),
                    isDirectory = directory,
                    isReadOnly = false,
                )
            },
            deleteOverride = { path, target ->
                deletions.add(path)
                assertEquals(Files.isDirectory(path), target.isDirectory)
                WindowsWarpRuntimeDeleteResult(deleted = true)
            },
        ).delete()

        assertEquals(listOf(runtimeFile, nestedDirectory, tunnelDirectory), deletions)
        assertEquals(deletions.size + 1, registrationChecks)
        assertEquals("encrypted", Files.readString(runtimeFile))
    }

    @Test
    fun `runtime tree cleanup stops before inspecting an entry when service reappears`() {
        val runtimeRoot = tempDirectory.resolve("WarpRuntime")
        val tunnelDirectory = runtimeRoot.resolve("ozero123456789")
        Files.createDirectories(tunnelDirectory)
        Files.writeString(tunnelDirectory.resolve("amneziawg.exe"), "binary")
        var registrationChecks = 0
        var inspections = 0
        var deletions = 0

        assertThrows(IllegalStateException::class.java) {
            WindowsWarpRuntimeTreeCleaner(
                runtimeRoot = runtimeRoot,
                tunnelDirectory = tunnelDirectory,
                assertTunnelUnregistered = {
                    registrationChecks++
                    if (registrationChecks == 2) error("service was registered again")
                },
                requireSecureDirectory = {},
                inspectOverride = {
                    inspections++
                    WindowsWarpRuntimeDeleteTarget(
                        role = WindowsWarpRuntimeFileRole.EXECUTABLE,
                        isDirectory = false,
                        isReadOnly = false,
                    )
                },
                deleteOverride = { _, _ ->
                    deletions++
                    WindowsWarpRuntimeDeleteResult(deleted = true)
                },
            ).delete()
        }

        assertEquals(2, registrationChecks)
        assertEquals(0, inspections)
        assertEquals(0, deletions)
    }
}
