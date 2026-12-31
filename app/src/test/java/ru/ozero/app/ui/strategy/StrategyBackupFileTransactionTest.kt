package ru.ozero.app.ui.strategy

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermissions

internal class StrategyBackupFileTransactionTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `restore refuses a dangling metadata link and reads the original once its target returns`() {
        val target = directory.resolve("unavailable.json")
        val path = Files.createSymbolicLink(directory.resolve("metadata.json"), target)
        val backup = StrategyBackupFile(path.toFile(), Any())
        val replacement = "[]".toByteArray()

        assertThrows(IOException::class.java) { backup.prepare(replacement) }
        assertTrue(Files.isSymbolicLink(path))
        assertFalse(Files.exists(target))

        val original = "[1]".toByteArray()
        Files.write(target, original)
        val recovered = backup.readOrWriteCommitted { null to it }
        assertArrayEquals(original, recovered)
        assertTrue(Files.isSymbolicLink(path))
    }

    @Test
    fun `inaccessible existing metadata is rejected during preparation without a write`() {
        val parent = Files.createDirectory(directory.resolve("held"))
        val file = parent.resolve("metadata.json").toFile()
        val original = "[]\n".toByteArray()
        val replacement = "[\"new\"]".toByteArray()
        file.writeBytes(original)
        val backup = StrategyBackupFile(file, Any())

        withParentPermissions(parent, "---------") {
            // Privileged users and filesystems without ordinary POSIX permissions
            // cannot establish this precondition; do not simulate it.
            assumeFalse(file.exists(), "requires an inaccessible child under the ordinary test UID")
            assumeTrue(parent.toFile().list() == null, "requires an unreadable parent")
            assertThrows(IOException::class.java) { backup.prepare(replacement) }
        }

        assertArrayEquals(original, file.readBytes())
        val retry = backup.prepare(replacement)
        retry.write()
        assertArrayEquals(replacement, file.readBytes())
        retry.rollback()
        assertArrayEquals(original, file.readBytes())
    }

    @Test
    fun `confirmed absence supports a write and restores absence`() {
        val file = directory.resolve("absent.json").toFile()
        val replacement = "[]".toByteArray()
        val backup = StrategyBackupFile(file, Any())

        assertFalse(file.exists())
        val write = backup.prepare(replacement)
        write.write()
        assertArrayEquals(replacement, file.readBytes())
        write.rollback()
        assertFalse(file.exists())
    }

    @Test
    fun `readable malformed metadata can be repaired and rolled back to exact bytes`() {
        val file = directory.resolve("malformed.json").toFile()
        val original = byteArrayOf(0xc3.toByte(), 0x28)
        val replacement = "[]".toByteArray()
        file.writeBytes(original)
        val backup = StrategyBackupFile(file, Any())

        val write = backup.prepare(replacement)
        write.write()
        assertArrayEquals(replacement, file.readBytes())
        write.rollback()
        assertArrayEquals(original, file.readBytes())
    }

    @Test
    fun `raw edit after preparation rejects a stale write even when logical data is unchanged`() {
        val file = directory.resolve("metadata.json").toFile()
        val original = "[]".toByteArray()
        val newer = " [ ]\n".toByteArray()
        val replacement = "[\"new\"]".toByteArray()
        file.writeBytes(original)
        val backup = StrategyBackupFile(file, Any())

        val write = backup.prepare(replacement)
        file.writeBytes(newer)
        assertThrows(IOException::class.java) { write.write() }
        write.rollback()
        assertArrayEquals(newer, file.readBytes())

        val retry = backup.prepare(replacement)
        retry.write()
        assertArrayEquals(replacement, file.readBytes())
        retry.rollback()
        assertArrayEquals(newer, file.readBytes())
    }

    @Test
    fun `raw edit after a backup write prevents rollback from erasing newer bytes`() {
        val file = directory.resolve("metadata.json").toFile()
        val original = "[]".toByteArray()
        val replacement = "[\"new\"]".toByteArray()
        val newer = "[ \"new\" ]\n".toByteArray()
        file.writeBytes(original)
        val backup = StrategyBackupFile(file, Any())

        val write = backup.prepare(replacement)
        write.write()
        assertArrayEquals(replacement, file.readBytes())
        file.writeBytes(newer)
        assertThrows(IOException::class.java) { write.rollback() }
        assertArrayEquals(newer, file.readBytes())
    }

    @Test
    fun `creation after absent snapshot rejects write and preserves the external file`() {
        val file = directory.resolve("created-after-prepare.json").toFile()
        val write = StrategyBackupFile(file, Any()).prepare("replacement".toByteArray())
        val external = "external".toByteArray()
        file.writeBytes(external)

        assertThrows(IOException::class.java) { write.write() }
        write.rollback()
        assertArrayEquals(external, file.readBytes())
    }

    @Test
    fun `deletion after existing snapshot rejects write and does not recreate the file`() {
        val file = directory.resolve("deleted-after-prepare.json").toFile()
        file.writeText("original")
        val write = StrategyBackupFile(file, Any()).prepare("replacement".toByteArray())
        assertTrue(file.delete())

        assertThrows(IOException::class.java) { write.write() }
        write.rollback()
        assertFalse(file.exists())
    }

    @Test
    fun `missing parent is not accepted as a confirmed absent snapshot`() {
        val file = directory.resolve("missing-parent").resolve("metadata.json").toFile()
        assertThrows(IOException::class.java) { StrategyBackupFile(file, Any()).prepare(byteArrayOf(1)) }
        assertFalse(file.exists())
    }

    @Test
    fun `owned read receives a copy and does not publish its mutations`() {
        val file = directory.resolve("read-only.json").toFile()
        val original = byteArrayOf(1, 2, 3)
        file.writeBytes(original)
        val result = StrategyBackupFile(file, Any()).readOrWriteCommitted { before ->
            checkNotNull(before)[0] = 9
            null to "read"
        }
        assertTrue(result == "read")
        assertArrayEquals(original, file.readBytes())
    }

    @Test
    fun `owned read rejects a concurrent creation rather than returning stale absence`() {
        val file = directory.resolve("read-conflict.json").toFile()
        val external = "external".toByteArray()
        val backup = StrategyBackupFile(file, Any())
        assertThrows(IOException::class.java) {
            backup.readOrWriteCommitted<String> { before ->
                assertTrue(before == null)
                file.writeBytes(external)
                null to "stale"
            }
        }
        assertArrayEquals(external, file.readBytes())
    }

    @Test
    fun `failed rollback deletion preserves the published file and allows an exact retry`() {
        val parent = Files.createDirectory(directory.resolve("held"))
        val file = parent.resolve("metadata.json").toFile()
        val replacement = "[]".toByteArray()
        val backup = StrategyBackupFile(file, Any())

        val write = backup.prepare(replacement)
        write.write()
        assertArrayEquals(replacement, file.readBytes())
        withParentPermissions(parent, "r-x------") {
            assumeFalse(parent.toFile().canWrite(), "requires a non-writable parent under the ordinary test UID")
            assertTrue(file.exists())
            assertArrayEquals(replacement, file.readBytes())
            assertThrows(IOException::class.java) { write.rollback() }
            assertArrayEquals(replacement, file.readBytes())
        }

        write.rollback()
        assertFalse(file.exists())
    }

    private inline fun withParentPermissions(parent: Path, permissions: String, block: () -> Unit) {
        assumeTrue(Files.getFileAttributeView(parent, PosixFileAttributeView::class.java) != null)
        val previous = Files.getPosixFilePermissions(parent)
        try {
            Files.setPosixFilePermissions(parent, PosixFilePermissions.fromString(permissions))
            block()
        } finally {
            Files.setPosixFilePermissions(parent, previous)
        }
    }
}
