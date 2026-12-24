package ru.ozero.desktop.settings

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class DesktopExecutableWorkspaceTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `concurrent native workspaces use one private cache and unique children`() {
        assumePosix()
        val root = tempDir.resolve("cache/ozero/runtime")
        val workers = Executors.newFixedThreadPool(4)
        try {
            val pending = (1..8).map {
                workers.submit<Path> { DesktopExecutableWorkspace.createInCache(root, "ozero-native-") }
            }
            val workspaces = pending.map { it.get(10, TimeUnit.SECONDS) }
            assertEquals(8, workspaces.toSet().size)
            assertTrue(workspaces.all { it.parent == root.toRealPath() })
            for (path in workspaces + listOf(root)) {
                assertEquals(PRIVATE, Files.getPosixFilePermissions(path))
            }
            workspaces.forEach(Files::delete)
            assertTrue(Files.list(root).use { it.findAny().isEmpty })
        } finally {
            workers.shutdownNow()
        }
    }

    @Test
    fun `writable foreign ancestor cannot receive native staging files`() {
        assumePosix()
        val unsafe = Files.createDirectory(tempDir.resolve("writable"))
        Files.setPosixFilePermissions(unsafe, PosixFilePermissions.fromString("rwxrwxrwx"))
        val parent = unsafe.resolve("ozero")
        assertThrows(IllegalArgumentException::class.java) {
            DesktopExecutableWorkspace.createInCache(parent.resolve("runtime"), "ozero-native-")
        }
        assertTrue(Files.notExists(parent))
    }

    @Test
    fun `safe ancestor symlink resolves but direct cache links or nonprivate roots are refused`() {
        assumePosix()
        val target = Files.createDirectory(tempDir.resolve("target"))
        val alias = Files.createSymbolicLink(tempDir.resolve("alias"), target)
        val root = alias.resolve("ozero/runtime")
        val workspace = DesktopExecutableWorkspace.createInCache(root, "ozero-native-")
        assertEquals(target.resolve("ozero/runtime").toRealPath(), workspace.parent)
        Files.delete(workspace)
        Files.setPosixFilePermissions(root, PosixFilePermissions.fromString("rwxr-xr-x"))
        assertThrows(IllegalArgumentException::class.java) {
            DesktopExecutableWorkspace.createInCache(root, "ozero-native-")
        }
        val link = Files.createSymbolicLink(root.resolveSibling("runtime-link"), target)
        assertThrows(IllegalArgumentException::class.java) {
            DesktopExecutableWorkspace.createInCache(link, "ozero-native-")
        }
        assertTrue(Files.list(root).use { it.findAny().isEmpty })
    }

    @Test
    fun `other platforms retain the normal private temporary workspace contract`() {
        val workspace = DesktopExecutableWorkspace.create("ozero-native-test-", linux = false)
        try {
            assertEquals(DesktopExecutableWorkspace.directory(false).toRealPath(), workspace.parent.toRealPath())
        } finally {
            Files.delete(workspace)
        }
    }

    private fun assumePosix() {
        assumeTrue(Files.getFileStore(tempDir).supportsFileAttributeView("posix"))
    }

    private companion object {
        val PRIVATE = PosixFilePermissions.fromString("rwx------")
    }
}
