package ru.ozero.app.ui.strategy

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal class DomainListManagedLoadTest {
    @TempDir
    lateinit var directory: Path

    private val builtIn = DomainList(
        "builtin-fixture",
        "Built-in row",
        listOf("example.invalid"),
        isBuiltIn = true,
    )
    private val custom = DomainList("custom-fixture", "Custom row", listOf("local.invalid"))

    @Test
    fun `ordinary manager startup never replaces malformed metadata but explicit repair can`() {
        val file = directory.resolve("domain_lists.json")
        val before = "{readable malformed domain metadata}".toByteArray(Charsets.UTF_8)
        Files.write(file, before)
        val store = FileDomainListStore(directory.toFile())
        val manager = DomainListManager(store, listOf(builtIn))

        val result = runCatching { manager.load() }
        assertArrayEquals(before, Files.readAllBytes(file), "startup is not explicit repair or restore")
        assertTrue(result.exceptionOrNull() is IOException)

        val repair = store.prepareBackupWrite(listOf(builtIn))
        repair.write()
        assertEquals(listOf(builtIn), manager.load())
        repair.rollback()
        assertArrayEquals(before, Files.readAllBytes(file))
    }

    @Test
    fun `unreachable existing domain metadata does not become seeded defaults`() {
        val parent = Files.createDirectory(directory.resolve("held"))
        val file = parent.resolve("domain_lists.json")
        val store = FileDomainListStore(parent.toFile())
        store.save(listOf(custom))
        val before = Files.readAllBytes(file)
        val manager = DomainListManager(store, listOf(builtIn))

        assumeTrue(Files.getFileAttributeView(parent, PosixFileAttributeView::class.java) != null)
        val previous = Files.getPosixFilePermissions(parent)
        try {
            Files.setPosixFilePermissions(parent, PosixFilePermissions.fromString("---------"))
            assumeFalse(file.toFile().exists(), "requires ordinary search permissions")
            assumeTrue(parent.toFile().list() == null)
            val result = runCatching { manager.load() }
            assertTrue(result.exceptionOrNull() is IOException, "unknown source is not empty")
        } finally {
            Files.setPosixFilePermissions(parent, previous)
        }
        assertArrayEquals(before, Files.readAllBytes(file))
        assertEquals(listOf(builtIn, custom), manager.load())
    }

    @Test
    fun `confirmed missing and explicitly empty metadata still seed and reopen defaults`() {
        val file = directory.resolve("domain_lists.json")
        val store = FileDomainListStore(directory.toFile())
        val manager = DomainListManager(store, listOf(builtIn))
        assertFalse(file.toFile().exists())
        assertEquals(listOf(builtIn), manager.load())
        assertEquals(listOf(builtIn), FileDomainListStore(directory.toFile()).load())

        Files.write(file, "[]\n".toByteArray(Charsets.UTF_8))
        assertEquals(listOf(builtIn), manager.load())
        assertEquals(listOf(builtIn), FileDomainListStore(directory.toFile()).load())
    }

    @Test
    fun `readable legacy rows retain custom entries filtered domains and active preference without rewriting`() {
        val file = directory.resolve("domain_lists.json")
        val raw = """
            [{"id":"builtin-fixture","name":"Older built-in","domains":["old.invalid"],
              "isActive":false,"isBuiltIn":true},
             {"id":"custom-fixture","name":"Custom row","domains":["local.invalid","not a hostname"]}]
        """.trimIndent().toByteArray(Charsets.UTF_8)
        Files.write(file, raw)
        val key = fileKey(file)
        val manager = DomainListManager(FileDomainListStore(directory.toFile()), listOf(builtIn))

        assertEquals(
            listOf(builtIn.copy(name = "Older built-in", isActive = false), custom),
            manager.load(),
        )
        assertArrayEquals(raw, Files.readAllBytes(file))
        assertFileKeyUnchanged(key, file)
    }

    @Test
    fun `actual newer same-owner write before managed load remains unchanged`() {
        val file = directory.resolve("domain_lists.json")
        val store = FileDomainListStore(directory.toFile())
        val manager = DomainListManager(store, listOf(builtIn))
        val entered = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val (read, before, key) = synchronized(store) {
                val pending = executor.submit<List<DomainList>> {
                    entered.countDown()
                    manager.load()
                }
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                // Both operations use the actual local store owner. The newer
                // explicit write wins before this pending load can acquire it.
                store.save(listOf(custom))
                assertEquals(listOf(custom), store.load())
                Triple(pending, Files.readAllBytes(file), fileKey(file))
            }
            assertEquals(listOf(builtIn, custom), read.get(5, TimeUnit.SECONDS))
            assertArrayEquals(before, Files.readAllBytes(file))
            assertFileKeyUnchanged(key, file)
        } finally {
            executor.shutdownNow()
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    @Test
    fun `nonempty managed read does not retire a previously prepared backup owner`() {
        val file = directory.resolve("domain_lists.json")
        val store = FileDomainListStore(directory.toFile())
        store.save(listOf(custom))
        val before = Files.readAllBytes(file)
        val key = fileKey(file)
        val prepared = store.prepareBackupWrite(listOf(builtIn))

        assertEquals(listOf(builtIn, custom), DomainListManager(store, listOf(builtIn)).load())
        assertArrayEquals(before, Files.readAllBytes(file))
        assertFileKeyUnchanged(key, file)

        prepared.write()
        assertEquals(listOf(builtIn), store.load())
        prepared.rollback()
        assertArrayEquals(before, Files.readAllBytes(file))
    }

    private fun fileKey(file: Path): Any? = Files.readAttributes(file, BasicFileAttributes::class.java).fileKey()

    private fun assertFileKeyUnchanged(expected: Any?, file: Path) {
        if (expected != null) assertEquals(expected, fileKey(file))
    }
}
