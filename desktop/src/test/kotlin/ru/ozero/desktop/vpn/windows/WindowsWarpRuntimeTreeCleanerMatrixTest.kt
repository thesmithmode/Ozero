package ru.ozero.desktop.vpn.windows

import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir

class WindowsWarpRuntimeTreeCleanerMatrixTest {
    @TempDir
    lateinit var tempDirectory: Path

    @Test
    fun `cleanup tolerates a disappearing runtime between enumeration and inspection`() {
        val root = tempDirectory.toAbsolutePath().normalize()
        val tunnel = Files.createDirectory(root.resolve("ozero123456789"))
        val file = Files.writeString(tunnel.resolve("amneziawg.exe"), "fixture")
        val checked = mutableListOf<Path>()
        WindowsWarpRuntimeTreeCleaner(
            runtimeRoot = root,
            tunnelDirectory = tunnel,
            assertTunnelUnregistered = {},
            requireSecureDirectory = { directory ->
                checked.add(directory)
                if (directory == root && checked.size == 1) {
                    Files.delete(file)
                    Files.delete(tunnel)
                }
            },
            deleteOverride = { _, _ -> error("An absent entry must never be deleted twice") },
        ).delete()
        assertEquals(listOf(root, root), checked)
    }

    @Test
    fun `missing file is skipped and tunnel directory is revalidated before the next inspection`() {
        val root = tempDirectory.toAbsolutePath().normalize()
        val tunnel = Files.createDirectory(root.resolve("ozero123456789"))
        val file = Files.writeString(tunnel.resolve("wintun.dll"), "fixture")
        val checked = mutableListOf<Path>()
        val failure = assertThrows(IllegalStateException::class.java) {
            WindowsWarpRuntimeTreeCleaner(
                runtimeRoot = root,
                tunnelDirectory = tunnel,
                assertTunnelUnregistered = {},
                requireSecureDirectory = { directory ->
                    checked.add(directory)
                    if (checked.size == 2) Files.delete(file)
                    if (checked.size == 4) error("tunnel ownership changed")
                },
                deleteOverride = { _, _ -> error("An absent or untrusted entry must not be deleted") },
            ).delete()
        }
        assertEquals("tunnel ownership changed", failure.message)
        assertEquals(listOf(root, tunnel, root, tunnel), checked)
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `nested symbolic link is rejected after verifying each ancestor without following the link`() {
        val root = tempDirectory.toAbsolutePath().normalize()
        val tunnel = Files.createDirectory(root.resolve("ozero123456789"))
        val nested = Files.createDirectories(tunnel.resolve("a/b"))
        val target = Files.writeString(root.resolve("unrelated"), "unchanged")
        Files.createSymbolicLink(nested.resolve("wintun.dll"), target)
        val checked = mutableListOf<Path>()
        val failure = assertThrows(IllegalArgumentException::class.java) {
            WindowsWarpRuntimeTreeCleaner(
                runtimeRoot = root,
                tunnelDirectory = tunnel,
                assertTunnelUnregistered = {},
                requireSecureDirectory = { checked.add(it) },
                deleteOverride = { _, _ -> error("An unsafe link must not reach deletion") },
            ).delete()
        }
        assertEquals("The Windows WARP runtime contains an unsafe filesystem entry.", failure.message)
        assertEquals(listOf(root, tunnel, nested, nested.parent, tunnel), checked)
        assertEquals("unchanged", Files.readString(target))
    }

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
