package ru.ozero.app.ui.strategy

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal class DomainListCommittedMutationTest {
    @TempDir
    lateinit var directory: Path

    private val custom = DomainList("local-fixture", "Local row", listOf("example.invalid"))
    private val builtIn = DomainList(
        "built-in-fixture",
        "Default row",
        listOf("default.invalid"),
        isBuiltIn = true,
    )

    @Test
    fun `failed manual toggle never reports a committed value and retry saves it`() {
        val store = FileDomainListStore(directory.toFile())
        val manager = DomainListManager(store, emptyList())
        val file = directory.resolve("domain_lists.json")
        store.save(listOf(custom))
        val before = Files.readAllBytes(file)
        assumePosix(file)
        val fileMode = Files.getPosixFilePermissions(file)
        val parentMode = Files.getPosixFilePermissions(directory)
        val result = try {
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("r--------"))
            Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("r-x------"))
            assumeFalse(Files.isWritable(file))
            assumeFalse(Files.isWritable(directory))
            runCatching { edit(manager) { manager.toggle(it, custom.id) } }
        } finally {
            Files.setPosixFilePermissions(directory, parentMode)
            Files.setPosixFilePermissions(file, fileMode)
        }
        assertArrayEquals(before, Files.readAllBytes(file))
        assertEquals(listOf(custom), reopened().load())
        assertTrue(result.exceptionOrNull() is IOException)

        val committed = edit(manager) { manager.toggle(it, custom.id) }
        assertEquals(listOf(custom.copy(isActive = false)), committed)
        assertEquals(committed, reopened().load())
    }

    @Test
    fun `ordinary edit after malformed startup refuses the source until explicit repair`() {
        val file = directory.resolve("domain_lists.json")
        val before = "{malformed local domain rows}".toByteArray(Charsets.UTF_8)
        Files.write(file, before)
        val store = FileDomainListStore(directory.toFile())
        val manager = DomainListManager(store, emptyList())
        assertThrows(IOException::class.java) { manager.load() }

        val result = runCatching { edit(manager) { manager.addCustom(it, "Added", listOf("local.invalid")) } }
        assertArrayEquals(before, Files.readAllBytes(file))
        assertTrue(result.exceptionOrNull() is IOException)

        store.prepareBackupWrite(listOf(custom)).write()
        val committed = edit(manager) { manager.addCustom(it, "Added", listOf("local.invalid")) }
        assertEquals(listOf("Local row", "Added"), committed.map(DomainList::name))
        assertEquals(committed, reopened().load())
    }

    @Test
    fun `unreadable existing metadata cannot become a new collection through manual add`() {
        val store = FileDomainListStore(directory.toFile())
        val manager = DomainListManager(store, emptyList())
        val file = directory.resolve("domain_lists.json")
        store.save(listOf(custom))
        val before = Files.readAllBytes(file)
        assumePosix(file)
        val mode = Files.getPosixFilePermissions(file)
        val result = try {
            // The old in-place writer can truncate this file despite being unable to read it.
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("-w-------"))
            assumeFalse(Files.isReadable(file))
            assumeTrue(Files.isWritable(file))
            runCatching { edit(manager) { manager.addCustom(it, "New row", listOf("local.invalid")) } }
        } finally {
            Files.setPosixFilePermissions(file, mode)
        }
        assertArrayEquals(before, Files.readAllBytes(file))
        assertTrue(result.exceptionOrNull() is IOException)
        val committed = edit(manager) { manager.addCustom(it, "New row", listOf("local.invalid")) }
        assertEquals(listOf("Local row", "New row"), committed.map(DomainList::name))
        assertEquals(committed, reopened().load())
    }

    @Test
    fun `raw newer source changed during an edit is preserved and requires fresh intent`() {
        val store = FileDomainListStore(directory.toFile())
        val manager = DomainListManager(store, emptyList())
        val file = directory.resolve("domain_lists.json")
        store.save(listOf(custom))
        val newer = """
            [{"id":"external-fixture","name":"Newer","domains":["newer.invalid"]}]
        """.trimIndent().toByteArray(Charsets.UTF_8)

        val result = runCatching {
            edit(manager) {
                Files.write(file, newer)
                manager.toggle(it, custom.id)
            }
        }
        assertArrayEquals(newer, Files.readAllBytes(file))
        assertTrue(result.exceptionOrNull() is IOException)
        val committed = edit(manager) { manager.addCustom(it, "Retry", listOf("local.invalid")) }
        assertEquals(listOf("Newer", "Retry"), committed.map(DomainList::name))
        assertEquals(committed, reopened().load())
    }

    @Test
    fun `independently delayed logical edits merge with current owned data rather than old snapshots`() {
        val store = FileDomainListStore(directory.toFile())
        val manager = DomainListManager(store, emptyList())
        store.save(listOf(custom))
        val earlier = delayedEdit(manager) { manager.toggle(it, custom.id) }
        val later = delayedEdit(manager) { manager.addCustom(it, "Added", listOf("local.invalid")) }
        val waiting = CountDownLatch(1)
        val release = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val pending = executor.submit<List<DomainList>> {
                waiting.countDown()
                assertTrue(release.await(5, TimeUnit.SECONDS))
                earlier()
            }
            assertTrue(waiting.await(5, TimeUnit.SECONDS))
            val firstReceipt = executor.submit<List<DomainList>> { later() }.get(5, TimeUnit.SECONDS)
            assertEquals(2, firstReceipt.size)
            assertEquals(firstReceipt, reopened().load())
            release.countDown()
            val lastReceipt = pending.get(5, TimeUnit.SECONDS)
            assertEquals(listOf("Local row", "Added"), lastReceipt.map(DomainList::name))
            assertFalse(lastReceipt.first().isActive)
            assertEquals(lastReceipt, reopened().load())
        } finally {
            release.countDown()
            executor.shutdownNow()
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    @Test
    fun `legacy built-in refresh and custom preservation survive committed edit and reopen`() {
        val file = directory.resolve("domain_lists.json")
        val raw = """
            [{"id":"built-in-fixture","name":"Older name","domains":["old.invalid"],
              "isActive":false,"isBuiltIn":true},
             {"id":"local-fixture","name":"Local row","domains":["example.invalid","not a host"]}]
        """.trimIndent().toByteArray(Charsets.UTF_8)
        Files.write(file, raw)
        val manager = DomainListManager(FileDomainListStore(directory.toFile()), listOf(builtIn))

        val committed = edit(manager) { manager.addCustom(it, "Added", listOf("local.invalid")) }
        assertEquals(builtIn.copy(name = "Older name", isActive = false), committed[0])
        assertEquals(custom, committed[1])
        assertEquals("Added", committed[2].name)
        assertEquals(committed, reopened(listOf(builtIn)).load())
        assertEquals(committed, FileDomainListStore(directory.toFile()).loadForBackup())

        val reset = edit(manager, manager::resetToDefaults)
        assertEquals(builtIn, reset[0])
        assertEquals(committed.drop(1), reset.drop(1))
        assertEquals(reset, reopened(listOf(builtIn)).load())
    }

    @Test
    fun `missing collection uses current built-ins and valid committed receipt passes strict backup read`() {
        val store = FileDomainListStore(directory.toFile())
        val manager = DomainListManager(store, listOf(builtIn))
        val committed = edit(manager) {
            manager.addCustom(it, "Added", listOf("local.invalid"))
        }
        assertEquals(builtIn, committed[0])
        assertEquals(listOf("local.invalid"), committed[1].domains)
        assertEquals(committed, reopened(listOf(builtIn)).load())
        assertEquals(committed, store.loadForBackup())
    }

    @Test
    fun `invalid newly entered domain refuses before publication and a valid retry remains backup readable`() {
        val file = directory.resolve("domain_lists.json")
        val store = FileDomainListStore(directory.toFile())
        val manager = DomainListManager(store, emptyList())
        store.save(listOf(custom))
        val before = Files.readAllBytes(file)

        val result = runCatching {
            edit(manager) { manager.addCustom(it, "Added", listOf("local.invalid", "not a host")) }
        }
        assertArrayEquals(before, Files.readAllBytes(file))
        assertTrue(result.exceptionOrNull() is IOException)
        assertEquals(listOf(custom), store.loadForBackup())

        val committed = edit(manager) { manager.addCustom(it, "Added", listOf("local.invalid")) }
        assertEquals(listOf("Local row", "Added"), committed.map(DomainList::name))
        assertEquals(committed, store.loadForBackup())
    }

    @Test
    fun `draft prevalidation keeps invalid input visible until corrected using the same store predicate`() {
        val invalid = parseDomainListDraft(" local.invalid \n\nnot a host\n Second.Invalid ")
        assertEquals(listOf("local.invalid", "not a host", "Second.Invalid"), invalid)
        assertFalse(invalid.all(::isValidDomainListEntry))

        val corrected = parseDomainListDraft(" local.invalid \n\n corrected.invalid \n Second.Invalid ")
        assertEquals(listOf("local.invalid", "corrected.invalid", "Second.Invalid"), corrected)
        assertTrue(corrected.all(::isValidDomainListEntry))
        val store = FileDomainListStore(directory.toFile())
        val manager = DomainListManager(store, emptyList())
        val committed = manager.update { manager.addCustom(it, "Added", corrected) }
        assertEquals(corrected, committed.single().domains)
        assertEquals(committed, store.loadForBackup())
    }

    @Test
    fun `same-value explicit edit retires old applied backup owner`() {
        val store = FileDomainListStore(directory.toFile())
        val manager = DomainListManager(store, emptyList())
        val file = directory.resolve("domain_lists.json")
        store.save(listOf(custom))
        val applied = store.prepareBackupWrite(listOf(custom.copy(name = "Transferred row")))
        applied.write()
        val before = Files.readAllBytes(file)

        val committed = edit(manager) { it }
        assertEquals("Transferred row", committed.single().name)
        val after = Files.readAllBytes(file)
        assertArrayEquals(before, after)
        assertThrows(IOException::class.java) { applied.rollback() }
        assertArrayEquals(after, Files.readAllBytes(file))
        assertEquals(committed, reopened().load())
    }

    private fun reopened(defaults: List<DomainList> = emptyList()) =
        DomainListManager(FileDomainListStore(directory.toFile()), defaults)

    private fun assumePosix(file: Path) =
        assumeTrue(Files.getFileAttributeView(file, PosixFileAttributeView::class.java) != null)

    private fun edit(
        manager: DomainListManager,
        transform: (List<DomainList>) -> List<DomainList>,
    ): List<DomainList> = manager.update(transform)

    private fun delayedEdit(
        manager: DomainListManager,
        transform: (List<DomainList>) -> List<DomainList>,
    ): () -> List<DomainList> = { manager.update(transform) }
}
