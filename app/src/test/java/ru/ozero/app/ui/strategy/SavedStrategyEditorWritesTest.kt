package ru.ozero.app.ui.strategy

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
internal class SavedStrategyEditorWritesTest {
    @TempDir
    lateinit var root: Path

    private val initial = SavedStrategy("fixture", "previous local text", name = "Previous title", addedAt = 1)

    @Test
    fun `initial load and scan metadata cannot publish over a later edit`() = runTest {
        for (operation in listOf("load", "verified", "best")) {
            val disk = FileSavedStrategyStore(Files.createDirectory(root.resolve(operation)).toFile())
            disk.save(listOf(initial))
            val reached = CountDownLatch(1)
            val release = CountDownLatch(1)
            val store = object : SavedStrategyStore by disk {
                override fun load(): List<SavedStrategy> {
                    val snapshot = disk.load()
                    if (operation == "load") {
                        reached.countDown()
                        check(release.await(5, TimeUnit.SECONDS))
                    }
                    return snapshot
                }

                override fun update(transform: (List<SavedStrategy>) -> List<SavedStrategy>): List<SavedStrategy> {
                    val snapshot = disk.update(transform)
                    if (operation != "load" && reached.count > 0) {
                        reached.countDown()
                        check(release.await(5, TimeUnit.SECONDS))
                    }
                    return snapshot
                }
            }
            val rows = MutableStateFlow(listOf(initial))
            val owner = SavedStrategyEditorWrites(store, rows)
            Executors.newFixedThreadPool(2).asCoroutineDispatcher().use { worker ->
                try {
                    val first = launch {
                        when (operation) {
                            "load" -> owner.load(worker)
                            "verified" -> owner.markVerified(setOf(initial.command), 123, worker)
                            else -> owner.markBestOnNetwork(setOf(initial.command), "wifi", worker)
                        }
                    }
                    runCurrent()
                    assertTrue(reached.await(4, TimeUnit.SECONDS))
                    val edit = launch { owner.write(initial.id, "Edited", initial.command, worker) }
                    runCurrent()
                    release.countDown()
                    first.join()
                    edit.join()
                    assertEquals("Edited", disk.load().single().name)
                    assertEquals(disk.load(), rows.value)
                } finally {
                    release.countDown()
                }
            }
        }
    }

    @Test
    fun `failed addition preserves committed collection and retries with actual receipt`() = runTest {
        refuseThenRetry(null)
    }

    @Test
    fun `failed edit preserves committed collection and retries with actual receipt`() = runTest {
        refuseThenRetry(initial.id)
    }

    @Test
    fun `duplicate addition and missing edit are refused but an unchanged edit succeeds`() = runTest {
        val disk = FileSavedStrategyStore(root.toFile()).also { it.save(listOf(initial)) }
        val rows = MutableStateFlow(emptyList<SavedStrategy>())
        val editor = SavedStrategyEditorWrites(disk, rows)
        assertFalse(editor.write(null, "Other", initial.command, Dispatchers.IO))
        assertEquals(listOf(initial), disk.load())
        rows.value = listOf(initial.copy(id = "missing"))
        assertFalse(editor.write("missing", "Draft", "new command", Dispatchers.IO))
        assertEquals(listOf(initial), disk.load())
        assertTrue(editor.write(initial.id, initial.name!!, initial.command, Dispatchers.IO))
        assertEquals(listOf(initial), disk.load())
    }

    @Test
    fun `duplicate receipt requires a completed store operation`() = runTest {
        var fail = false
        val store = object : SavedStrategyStore {
            override fun load() = listOf(initial)
            override fun save(strategies: List<SavedStrategy>) = Unit
            override fun update(transform: (List<SavedStrategy>) -> List<SavedStrategy>): List<SavedStrategy> {
                val result = transform(listOf(initial))
                if (fail) throw IOException("write failed")
                return result
            }
        }
        val editor = SavedStrategyEditorWrites(store, MutableStateFlow(listOf(initial)))
        var duplicate = false
        assertFalse(editor.write(null, "Other", initial.command, Dispatchers.IO) { duplicate = it })
        assertTrue(duplicate)
        fail = true
        assertFalse(editor.write(null, "Other", initial.command, Dispatchers.IO) { duplicate = it })
        assertFalse(duplicate)
    }

    @Test
    fun `editing to another strategy command and renaming an existing duplicate succeeds`() = runTest {
        val other = SavedStrategy("other", "other command", name = "Other", addedAt = 2)
        val disk = FileSavedStrategyStore(root.toFile()).also { it.save(listOf(initial, other)) }
        val rows = MutableStateFlow(disk.load())
        val editor = SavedStrategyEditorWrites(disk, rows)
        assertTrue(editor.write(initial.id, "Draft", other.command, Dispatchers.IO))
        val duplicate = initial.copy(name = "Draft", command = other.command)
        assertEquals(listOf(duplicate, other), disk.load())
        assertTrue(editor.write(initial.id, "Renamed", other.command, Dispatchers.IO))
        assertEquals(listOf(duplicate.copy(name = "Renamed"), other), disk.load())
    }

    @Test
    fun `rename confirms the requested id and normalized name on latest durable rows`() = runTest {
        val restored = initial.copy(command = "restored label", isPinned = true, lastVerifiedAtMs = 3)
        val other = SavedStrategy("other", "distinct label", addedAt = 2)
        val disk = FileSavedStrategyStore(root.toFile()).also { it.save(listOf(restored, other)) }
        val rows = MutableStateFlow(listOf(initial))
        val editor = SavedStrategyEditorWrites(disk, rows)

        assertTrue(editor.rename(initial.id, "Renamed", Dispatchers.IO))
        assertEquals(listOf(restored.copy(name = "Renamed"), other), rows.value)
        assertTrue(editor.rename(initial.id, "  ", Dispatchers.IO))
        val committed = listOf(restored.copy(name = null), other)
        assertEquals(committed, FileSavedStrategyStore(root.toFile()).load())
        assertFalse(editor.rename("missing", "Renamed", Dispatchers.IO))
        assertEquals(committed, rows.value)
        assertEquals(committed, disk.load())
    }

    @Test
    fun `refused rename does not acknowledge a draft and successful retry preserves restored fields`() = runTest {
        val restored = initial.copy(command = "restored label", isPinned = true)
        val disk = FileSavedStrategyStore(root.toFile()).also { it.save(listOf(restored)) }
        val file = root.resolve("saved_strategies.json")
        val valid = Files.readAllBytes(file)
        val refused = "{malformed local metadata}".toByteArray()
        Files.write(file, refused)
        val rows = MutableStateFlow(listOf(initial))
        val editor = SavedStrategyEditorWrites(disk, rows)

        assertFalse(editor.rename(initial.id, "Draft", Dispatchers.IO))
        assertContentEquals(refused, Files.readAllBytes(file))
        Files.write(file, valid)
        assertTrue(editor.rename(initial.id, "Draft", Dispatchers.IO))
        assertEquals(listOf(restored.copy(name = "Draft")), rows.value)
        assertEquals(rows.value, disk.load())
    }

    @Test
    fun `command only edit preserves latest title and metadata and confirms same id`() = runTest {
        val restored = initial.copy(name = "Restored title", isPinned = true, lastVerifiedAtMs = 3)
        val other = SavedStrategy("other", "other label", addedAt = 2)
        val disk = FileSavedStrategyStore(root.toFile()).also { it.save(listOf(restored, other)) }
        val rows = MutableStateFlow(listOf(initial))
        val editor = SavedStrategyEditorWrites(disk, rows)

        // Existing edits permit a duplicate command. Preserve normalization and the current title.
        assertTrue(editor.editCommand(initial.id, "  other label  ", Dispatchers.IO))
        val committed = listOf(restored.copy(command = "other label"), other)
        assertEquals(committed, rows.value)
        assertEquals(committed, disk.loadForBackup())
        val file = root.resolve("saved_strategies.json")
        val before = Files.readAllBytes(file)
        assertFalse(editor.editCommand("missing", "other label", Dispatchers.IO))
        assertEquals(committed, rows.value)
        assertContentEquals(before, Files.readAllBytes(file))
    }

    @Test
    fun `refused command only edit preserves restored title and retries with a real receipt`() = runTest {
        val restored = initial.copy(name = "Restored title", isPinned = true)
        val disk = FileSavedStrategyStore(root.toFile()).also { it.save(listOf(restored)) }
        val file = root.resolve("saved_strategies.json")
        val valid = Files.readAllBytes(file)
        val refused = "{malformed local metadata}".toByteArray()
        Files.write(file, refused)
        val rows = MutableStateFlow(listOf(initial))
        val editor = SavedStrategyEditorWrites(disk, rows)

        assertFalse(editor.editCommand(initial.id, "draft label", Dispatchers.IO))
        assertContentEquals(refused, Files.readAllBytes(file))
        Files.write(file, valid)
        assertTrue(editor.editCommand(initial.id, "draft label", Dispatchers.IO))
        assertEquals(listOf(restored.copy(command = "draft label")), rows.value)
        assertEquals(rows.value, disk.loadForBackup())
    }

    @Test
    fun `unchanged confirmation reads current durable identity without rewriting metadata`() = runTest {
        val restored = initial.copy(command = "restored label", isPinned = true, lastVerifiedAtMs = 3)
        val other = SavedStrategy("other", "distinct label", addedAt = 2)
        val disk = FileSavedStrategyStore(root.toFile()).also { it.save(listOf(restored, other)) }
        val file = root.resolve("saved_strategies.json")
        val before = Files.readAllBytes(file)
        val rows = MutableStateFlow(listOf(initial))
        var writes = 0
        val store = object : SavedStrategyStore by disk {
            override fun update(transform: (List<SavedStrategy>) -> List<SavedStrategy>): List<SavedStrategy> {
                writes++
                return disk.update(transform)
            }

            override fun save(strategies: List<SavedStrategy>) {
                writes++
                disk.save(strategies)
            }
        }
        val editor = SavedStrategyEditorWrites(store, rows)

        assertTrue(editor.confirmExisting(initial.id, Dispatchers.IO))
        assertEquals(listOf(restored, other), rows.value)
        assertFalse(editor.confirmExisting("missing", Dispatchers.IO))
        assertEquals(listOf(restored, other), rows.value)
        assertEquals(rows.value, disk.loadForBackup())
        assertEquals(0, writes)
        assertContentEquals(before, Files.readAllBytes(file))
    }

    @Test
    fun `unchanged confirmation refuses malformed readable row and retries without rewriting`() = runTest {
        val disk = FileSavedStrategyStore(root.toFile()).also { it.save(listOf(initial)) }
        val file = root.resolve("saved_strategies.json")
        val valid = Files.readAllBytes(file)
        val malformed = """[{"id":"fixture","command":"restored label","isPinned":"invalid"}]""".toByteArray()
        Files.write(file, malformed)
        assertEquals(initial.id, disk.load().single().id)
        val rows = MutableStateFlow(listOf(initial))
        val editor = SavedStrategyEditorWrites(disk, rows)

        assertFalse(editor.confirmExisting(initial.id, Dispatchers.IO))
        assertContentEquals(malformed, Files.readAllBytes(file))
        Files.write(file, valid)
        assertTrue(editor.confirmExisting(initial.id, Dispatchers.IO))
        assertEquals(listOf(initial), rows.value)
        assertContentEquals(valid, Files.readAllBytes(file))
    }

    @Test
    fun `cancelled unchanged confirmation never acknowledges a delayed read`() = runTest {
        val disk = FileSavedStrategyStore(root.toFile()).also { it.save(listOf(initial)) }
        val file = root.resolve("saved_strategies.json")
        val before = Files.readAllBytes(file)
        val reached = CountDownLatch(1)
        val release = CountDownLatch(1)
        val store = object : SavedStrategyStore by disk {
            override fun loadForBackup(): List<SavedStrategy> {
                val durable = disk.loadForBackup()
                reached.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                return durable
            }
        }
        val editor = SavedStrategyEditorWrites(store, MutableStateFlow(listOf(initial)))
        var acknowledged = false
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { worker ->
            try {
                val pending = launch { acknowledged = editor.confirmExisting(initial.id, worker) }
                runCurrent()
                assertTrue(reached.await(4, TimeUnit.SECONDS))
                pending.cancel()
                release.countDown()
                pending.join()
                assertTrue(pending.isCancelled)
                assertFalse(acknowledged)
            } finally {
                release.countDown()
            }
        }
        assertContentEquals(before, Files.readAllBytes(file))
    }

    @Test
    fun `clock rollback at the row limit does not report an evicted addition as saved`() = runTest {
        val disk = FileSavedStrategyStore(root.toFile(), maxUnpinned = 2)
        val tomorrow = System.currentTimeMillis() + TimeUnit.DAYS.toMillis(1)
        val first = initial.copy(addedAt = tomorrow)
        val second = initial.copy(id = "second", command = "second text", addedAt = tomorrow + 1)
        disk.save(listOf(first, second))
        val rows = MutableStateFlow(disk.load())
        val editor = SavedStrategyEditorWrites(disk, rows)

        assertFalse(editor.write(null, "", "draft text", Dispatchers.IO))
        assertEquals(listOf(first, second), rows.value)
        assertEquals(rows.value, FileSavedStrategyStore(root.toFile()).load())
        assertTrue(editor.delete(first.id, Dispatchers.IO))
        assertTrue(editor.write(null, "", "draft text", Dispatchers.IO))
        assertEquals(listOf(second.command, "draft text"), rows.value.map { it.command })
        assertEquals(null, rows.value.last().name)
    }

    @Test
    fun `blank name clears title and edited command is trimmed`() = runTest {
        val disk = FileSavedStrategyStore(root.toFile()).also { it.save(listOf(initial)) }
        val rows = MutableStateFlow(listOf(initial))
        val editor = SavedStrategyEditorWrites(disk, rows)

        assertTrue(editor.write(initial.id, "  ", "  changed command  ", Dispatchers.IO))
        val expected = listOf(initial.copy(name = null, command = "changed command"))
        assertEquals(expected, disk.load())
        assertEquals(expected, rows.value)
    }

    @Test
    fun `manual addition preserves command whitespace and clears blank title`() = runTest {
        val disk = FileSavedStrategyStore(root.toFile()).also { it.save(listOf(initial)) }
        val rows = MutableStateFlow(listOf(initial))
        val editor = SavedStrategyEditorWrites(disk, rows)

        assertTrue(editor.write(null, "  ", "  new command  ", Dispatchers.IO))
        assertEquals(disk.load(), rows.value)
        val added = rows.value.single { it.id != initial.id }
        assertEquals(null, added.name)
        assertEquals("  new command  ", added.command)
    }

    @Test
    fun `receipt requires name and command to match the same durable row`() = runTest {
        val disk = FileSavedStrategyStore(root.toFile()).also { it.save(listOf(initial)) }
        val projections = listOf<(SavedStrategy) -> SavedStrategy>(
            { it.copy(name = initial.name) },
            { it.copy(command = initial.command) },
            { it.copy(id = "replacement") },
        )
        for (project in projections) {
            disk.save(listOf(initial))
            val receiptStore = object : SavedStrategyStore by disk {
                override fun update(transform: (List<SavedStrategy>) -> List<SavedStrategy>) =
                    disk.update { current -> transform(current).map(project) }
            }
            val rows = MutableStateFlow(disk.load())
            val editor = SavedStrategyEditorWrites(receiptStore, rows)
            assertFalse(editor.write(initial.id, "Draft", "draft text", Dispatchers.IO))
            assertEquals(listOf(project(initial.copy(name = "Draft", command = "draft text"))), rows.value)
            assertEquals(rows.value, FileSavedStrategyStore(root.toFile()).load())
        }
    }

    @Test
    fun `partial edit receipt requires the actual requested field and retry can confirm it`() = runTest {
        val disk = FileSavedStrategyStore(root.toFile()).also { it.save(listOf(initial)) }
        for (rename in listOf(true, false)) {
            disk.save(listOf(initial))
            val restored = initial.copy(name = "Restored title", command = "restored command", isPinned = true)
            var replace = true
            val store = object : SavedStrategyStore by disk {
                override fun update(transform: (List<SavedStrategy>) -> List<SavedStrategy>): List<SavedStrategy> =
                    disk.update { current -> if (replace) listOf(restored) else transform(current) }
            }
            val rows = MutableStateFlow(listOf(initial))
            val editor = SavedStrategyEditorWrites(store, rows)
            suspend fun edit(): Boolean = if (rename) {
                editor.rename(initial.id, "Draft title", Dispatchers.IO)
            } else {
                editor.editCommand(initial.id, "draft command", Dispatchers.IO)
            }
            assertFalse(edit())
            assertEquals(listOf(restored), rows.value)
            assertEquals(rows.value, disk.loadForBackup())
            replace = false
            assertTrue(edit())
            val expected = if (rename) restored.copy(name = "Draft title") else restored.copy(command = "draft command")
            assertEquals(listOf(expected), rows.value)
            assertEquals(rows.value, disk.loadForBackup())
        }
    }

    private suspend fun refuseThenRetry(id: String?) {
        val parent = Files.createDirectory(root.resolve("metadata"))
        val file = parent.resolve("saved_strategies.json")
        val disk = FileSavedStrategyStore(parent.toFile()).also { it.save(listOf(initial)) }
        var fail = true
        val store = object : SavedStrategyStore by disk {
            override fun update(transform: (List<SavedStrategy>) -> List<SavedStrategy>): List<SavedStrategy> {
                if (fail) throw IOException("write failed")
                return disk.update(transform)
            }
        }
        val rows = MutableStateFlow(disk.load())
        val editor = SavedStrategyEditorWrites(store, rows)
        val before = Files.readAllBytes(file)
        assertFalse(editor.write(id, "Draft title", "local draft text", Dispatchers.IO))
        assertContentEquals(before, Files.readAllBytes(file))
        assertEquals(listOf(initial), rows.value)
        assertEquals(rows.value, disk.load())
        fail = false
        assertTrue(editor.write(id, "Draft title", "local draft text", Dispatchers.IO))
        assertEquals(rows.value, FileSavedStrategyStore(parent.toFile()).load())
        val edited = rows.value.single { it.name == "Draft title" }
        assertEquals("local draft text", edited.command)
        if (id == null) assertTrue(initial in rows.value) else assertEquals(initial.id, edited.id)
    }

    @Test
    fun `write and reload failures still return a failure receipt and keep visible rows`() = runTest {
        val store = object : SavedStrategyStore {
            override fun load(): List<SavedStrategy> = throw IOException("read failed")
            override fun save(strategies: List<SavedStrategy>) = throw IOException("write failed")
            override fun update(transform: (List<SavedStrategy>) -> List<SavedStrategy>): List<SavedStrategy> =
                throw IOException("write failed")
        }
        val rows = MutableStateFlow(listOf(initial))
        assertFalse(SavedStrategyEditorWrites(store, rows).write(initial.id, "Draft", "draft", Dispatchers.IO))
        assertEquals(listOf(initial), rows.value)
    }
}
