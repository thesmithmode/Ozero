package ru.ozero.app.ui.strategy

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermissions

internal class SavedStrategyCommittedMutationTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `failed local rename never returns an uncommitted title and permits retry`() {
        val parent = Files.createDirectory(directory.resolve("metadata"))
        val file = parent.resolve("saved_strategies.json")
        val store = FileSavedStrategyStore(parent.toFile())
        val original = SavedStrategy("fixture", "fixture-metadata", "Previous title", addedAt = 1)
        store.save(listOf(original))
        val before = Files.readAllBytes(file)
        assumeTrue(Files.getFileAttributeView(parent, PosixFileAttributeView::class.java) != null)
        val previousParent = Files.getPosixFilePermissions(parent)
        val previousFile = Files.getPosixFilePermissions(file)
        try {
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("r--------"))
            Files.setPosixFilePermissions(parent, PosixFilePermissions.fromString("r-x------"))
            assumeFalse(file.toFile().canWrite(), "requires ordinary file permissions")
            assumeFalse(parent.toFile().canWrite(), "requires ordinary directory permissions")

            val outcome = runCatching { store.rename(original.id, "New title") }
            assertArrayEquals(before, Files.readAllBytes(file))
            assertEquals(listOf(original), store.load())
            assertTrue(
                outcome.exceptionOrNull() is IOException,
                "failed update must report IOException instead of a success receipt",
            )
        } finally {
            Files.setPosixFilePermissions(parent, previousParent)
            Files.setPosixFilePermissions(file, previousFile)
        }
        val renamed = store.rename(original.id, "New title")
        assertEquals(listOf(original.copy(name = "New title")), renamed)
        assertEquals(renamed, FileSavedStrategyStore(parent.toFile()).load())
    }

    @Test
    fun `successful add reports exactly the stored bounded collection`() {
        val store = FileSavedStrategyStore(directory.toFile(), maxUnpinned = 1)
        val pinned = SavedStrategy("pinned", "fixture-pinned", "Pinned row", isPinned = true, addedAt = 1)
        val older = SavedStrategy("older", "fixture-old", "Older row", addedAt = 2)
        store.save(listOf(pinned, older))

        val returned = store.addWithName("New row", "fixture-new")
        val persisted = FileSavedStrategyStore(directory.toFile(), maxUnpinned = 1).load()
        assertEquals(listOf("Pinned row", "New row"), persisted.map { it.name })
        assertFalse(persisted.any { it.id == older.id })
        assertEquals(persisted, returned, "a successful add must not publish the trimmed older row")
    }

    @Test
    fun `raw change during a prepared interactive transform cannot be overwritten`() {
        val file = directory.resolve("saved_strategies.json")
        val store = FileSavedStrategyStore(directory.toFile())
        val original = SavedStrategy("fixture", "fixture-metadata", "Previous title", addedAt = 1)
        store.save(listOf(original))
        val newer = """
            [ { "id":"fixture", "command":"fixture-metadata", "name":"Newer title", "addedAt":1 } ]
        """.trimIndent().toByteArray()

        val outcome = runCatching {
            store.update { previous ->
                // Exact bytes changed by a distinct local writer before this edit publishes.
                Files.write(file, newer)
                previous.map { it.copy(name = "Stale title") }
            }
        }
        assertArrayEquals(newer, Files.readAllBytes(file))
        assertTrue(outcome.exceptionOrNull() is IOException)
        assertEquals("Newer title", store.load().single().name)
    }

    @Test
    fun `interactive addition never replaces malformed metadata but explicit repair can`() {
        val file = directory.resolve("saved_strategies.json")
        val store = FileSavedStrategyStore(directory.toFile())
        val malformed = "{readable malformed metadata}".toByteArray()
        Files.write(file, malformed)

        val outcome = runCatching { store.addWithName("New row", "fixture-new") }
        assertArrayEquals(malformed, Files.readAllBytes(file))
        assertTrue(outcome.exceptionOrNull() is IOException)

        val replacement = SavedStrategy("fixture", "fixture-metadata", "Explicit repair", addedAt = 1)
        val repair = store.prepareBackupWrite(listOf(replacement))
        repair.write()
        assertEquals(listOf(replacement), store.load())
        repair.rollback()
        assertArrayEquals(malformed, Files.readAllBytes(file))
    }

    @Test
    fun `same-value interactive receipt retires an earlier applied backup owner`() {
        val file = directory.resolve("saved_strategies.json")
        val store = FileSavedStrategyStore(directory.toFile())
        val original = SavedStrategy("fixture", "fixture-metadata", "Previous title", addedAt = 1)
        val imported = original.copy(name = "Imported title")
        store.save(listOf(original))
        val prepared = store.prepareBackupWrite(listOf(imported))
        prepared.write()
        val before = Files.readAllBytes(file)

        val confirmed = store.rename(imported.id, checkNotNull(imported.name))
        assertEquals(listOf(imported), confirmed)
        assertArrayEquals(before, Files.readAllBytes(file))
        assertThrows(IOException::class.java) { prepared.rollback() }
        assertArrayEquals(before, Files.readAllBytes(file))
        assertEquals(confirmed, store.load())
    }

    @Test
    fun `valid legacy collection remains editable and confirmed empty data accepts a new row`() {
        val file = directory.resolve("saved_strategies.json")
        val store = FileSavedStrategyStore(directory.toFile())
        Files.write(file, """[{"id":"legacy","command":"fixture-legacy"}]""".toByteArray(Charsets.UTF_8))

        val renamed = store.rename("legacy", "Renamed legacy row")
        assertEquals(
            listOf(SavedStrategy("legacy", "fixture-legacy", "Renamed legacy row", addedAt = 0)),
            renamed,
        )
        assertEquals(renamed, FileSavedStrategyStore(directory.toFile()).load())

        Files.write(file, "[]".toByteArray(Charsets.UTF_8))
        val added = store.addWithName("New row", "fixture-new")
        assertEquals("New row", added.single().name)
        assertEquals(added, FileSavedStrategyStore(directory.toFile()).load())
    }
}
