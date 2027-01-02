package ru.ozero.desktop.engines.gfvpn

import com.sun.nio.file.ExtendedOpenOption
import java.io.UncheckedIOException
import java.nio.channels.FileChannel
import java.nio.file.AccessDeniedException
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir

class GfVpnRuntimeDirectoryTest {
    @Test
    @EnabledOnOs(OS.LINUX)
    fun closingStagedEngineUnlinksDanglingWorkspaceWithoutFollowingIt(@TempDir parent: Path) {
        val workspace = Files.createSymbolicLink(parent.resolve("runtime"), parent.resolve("missing"))
        val engine = GfVpnV2Engine(binaries = { null }, workingRoot = parent)

        StagedGfVpnV2Engine(engine, workspace).close()

        assertTrue(Files.notExists(workspace, LinkOption.NOFOLLOW_LINKS))
        assertTrue(Files.isDirectory(parent))
    }

    @Test
    fun observesOnlyTheFirstRemovalOfAnOwnedDirectory(@TempDir tempDir: Path) {
        val directory = Files.createDirectories(tempDir.resolve("owned").resolve("nested")).parent
        Files.writeString(directory.resolve("nested").resolve("fixture"), "delete")
        val sentinel = Files.writeString(tempDir.resolve("other"), "keep")
        val denied = UncheckedIOException(AccessDeniedException("fixture"))
        var fail = true
        val observation = GfVpnRemovalObservation {
            if (fail) throw denied
            removeGfVpnRuntimeDirectory(it)
        }
        assertSame(denied, assertThrows(UncheckedIOException::class.java) { observation.remove(directory) })
        assertEquals(GfVpnRemovalObservation.Outcome.IO_DENIED, observation.first)
        fail = false
        observation.remove(directory)
        assertEquals(GfVpnRemovalObservation.Outcome.IO_DENIED, observation.first)
        assertFalse(Files.exists(directory))
        assertEquals("keep", Files.readString(sentinel))
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun windowsRetriesAfterTheConfigHandleIsReleased(@TempDir parent: Path) {
        val root = Files.createDirectory(parent.resolve("runtime"))
        val config = Files.createFile(root.resolve("config.json"))
        var blocked = false
        FileChannel.open(config, StandardOpenOption.READ, ExtendedOpenOption.NOSHARE_DELETE).use { handle ->
            removeGfVpnRuntimeDirectory(root) { entry ->
                try {
                    Files.deleteIfExists(entry)
                } catch (failure: FileSystemException) {
                    assertEquals(config, entry)
                    assertTrue(handle.isOpen)
                    blocked = true
                    handle.close()
                    throw failure
                }
            }
        }
        assertTrue(blocked)
        assertFalse(Files.exists(root))
    }

    @Test
    fun cancelledWindowsStartupRetriesOnlyTheLockedEntryAndRestoresInterruption(@TempDir parent: Path) {
        val root = Files.createDirectory(parent.resolve("runtime"))
        val config = Files.createFile(root.resolve("config.json"))
        val sibling = Files.writeString(parent.resolve("other-session"), "untouched")
        val attempts = mutableListOf<Path>()
        Thread.currentThread().interrupt()
        try {
            removeGfVpnRuntimeDirectory(root, windows = true) { path ->
                attempts.add(path)
                if (attempts.size == 1) throw FileSystemException(path.toString())
                Files.deleteIfExists(path)
            }
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
        assertEquals(listOf(config, config, root), attempts)
        assertFalse(Files.exists(root))
        assertEquals("untouched", Files.readString(sibling))
    }

    @Test
    fun persistentLockRemainsAnErrorAndNeverExpandsTheCleanupScope(@TempDir parent: Path) {
        val root = Files.createDirectory(parent.resolve("runtime"))
        val locked = FileSystemException(root.toString())
        val other = root.resolve("later")
        var attempts = 0
        val failure = assertThrows(FileSystemException::class.java) {
            removeGfVpnRuntimeDirectory(root, windows = true) { path ->
                assertEquals(root, path)
                attempts++
                if (attempts == 1) Files.createFile(other)
                if (attempts > 10) error("retry limit exceeded")
                throw locked
            }
        }
        assertSame(locked, failure)
        assertTrue(attempts in 2..10)
        assertTrue(Files.exists(other))
    }

    @Test
    fun permissionErrorsAndNonWindowsFailuresAreImmediate(@TempDir root: Path) {
        for (windows in listOf(true, false)) {
            val failure = if (windows) AccessDeniedException(root.toString()) else FileSystemException(root.toString())
            var attempts = 0
            val thrown = assertThrows(FileSystemException::class.java) {
                removeGfVpnRuntimeDirectory(root, windows) {
                    attempts++
                    throw failure
                }
            }
            assertSame(failure, thrown)
            assertEquals(1, attempts)
        }
    }
}
