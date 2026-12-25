package ru.ozero.app.ui.strategy

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class StrategyMetadataRecoveryMatrixTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `domain backup rejects malformed rows without silently replacing the source`() {
        val cases = listOf(
            "missing id" to """[{"name":"Local","domains":["example.org"]}]""",
            "non-string id" to """[{"id":7,"name":"Local","domains":["example.org"]}]""",
            "non-string name" to """[{"id":"id","name":false,"domains":["example.org"]}]""",
            "missing domains" to """[{"id":"id","name":"Local"}]""",
            "non-array domains" to """[{"id":"id","name":"Local","domains":"example.org"}]""",
            "non-string domain" to """[{"id":"id","name":"Local","domains":[42]}]""",
            "invalid domain" to """[{"id":"id","name":"Local","domains":["not a host"]}]""",
            "invalid active" to """[{"id":"id","name":"Local","domains":[],"isActive":"false"}]""",
            "invalid ownership" to """[{"id":"id","name":"Local","domains":[],"isBuiltIn":1}]""",
        )
        cases.forEachIndexed { index, (label, json) ->
            val name = "domains-$index.json"
            val path = directory.resolve(name)
            val original = json.toByteArray()
            Files.write(path, original)
            val store = FileDomainListStore(directory.toFile(), name)
            assertThrows(Exception::class.java, { store.loadForBackup() }, label)
            assertArrayEquals(original, Files.readAllBytes(path), label)
        }
    }

    @Test
    fun `saved strategy backup rejects malformed choices without discarding them`() {
        val cases = listOf(
            "missing id" to """[{"command":"--safe"}]""",
            "non-string id" to """[{"id":1,"command":"--safe"}]""",
            "missing command" to """[{"id":"id"}]""",
            "non-string command" to """[{"id":"id","command":false}]""",
            "invalid name" to """[{"id":"id","command":"--safe","name":42}]""",
            "invalid pin" to """[{"id":"id","command":"--safe","isPinned":"true"}]""",
            "non-object row" to """[null]""",
        )
        cases.forEachIndexed { index, (label, json) ->
            val name = "saved-$index.json"
            val path = directory.resolve(name)
            val original = json.toByteArray()
            Files.write(path, original)
            val store = FileSavedStrategyStore(directory.toFile(), name)
            assertThrows(Exception::class.java, { store.loadForBackup() }, label)
            assertArrayEquals(original, Files.readAllBytes(path), label)
        }
    }

    @Test
    fun `invalid source blocks a committed edit until explicit replacement`() {
        val path = directory.resolve("domain_lists.json")
        val original = """[{"id":"broken","name":"List","domains":["a.example"]}] trailing""".toByteArray()
        Files.write(path, original)
        val manager = DomainListManager(FileDomainListStore(directory.toFile()), emptyList())
        assertThrows(IOException::class.java) { manager.update { it + DomainList("new", "New", listOf("b.example")) } }
        assertArrayEquals(original, Files.readAllBytes(path))

        val store = FileDomainListStore(directory.toFile())
        store.save(listOf(DomainList("old", "Old", listOf("a.example"))))
        val recovered = DomainListManager(store, emptyList())
            .update { it + DomainList("new", "New", listOf("b.example")) }
        assertEquals(listOf("old", "new"), recovered.map { it.id })
        assertEquals(recovered, store.loadForBackup())
    }

    @Test
    fun `invalid UTF8 and directory paths are reported without repairing source`() {
        val invalid = directory.resolve("invalid.json")
        val original = byteArrayOf(0x5b, 0xc3.toByte(), 0x28, 0x5d)
        Files.write(invalid, original)
        assertThrows(Exception::class.java) {
            FileDomainListStore(directory.toFile(), "invalid.json").loadForBackup()
        }
        assertArrayEquals(original, Files.readAllBytes(invalid))

        val folder = Files.createDirectory(directory.resolve("folder.json"))
        val marker = "unchanged".toByteArray()
        val sentinel = Files.write(folder.resolve("keep.txt"), marker)
        assertThrows(IOException::class.java) {
            FileSavedStrategyStore(directory.toFile(), "folder.json").loadForBackup()
        }
        assertArrayEquals(marker, Files.readAllBytes(sentinel))
    }

    @Test
    fun `missing metadata is distinct from invalid metadata and needs no repair`() {
        val domains = FileDomainListStore(directory.toFile(), "missing-domains.json")
        val saved = FileSavedStrategyStore(directory.toFile(), "missing-saved.json")
        assertTrue(domains.loadForBackup().isEmpty())
        assertTrue(saved.loadForBackup().isEmpty())
        assertFalse(Files.exists(directory.resolve("missing-domains.json")))
        assertFalse(Files.exists(directory.resolve("missing-saved.json")))
    }

    @Test
    fun `rollback of a new restore removes only the file that restore created`() {
        val path = directory.resolve("domain_lists.json")
        val store = FileDomainListStore(directory.toFile())
        val write = store.prepareBackupWrite(listOf(DomainList("restored", "Restored", listOf("a.example"))))
        write.rollback()
        assertFalse(Files.exists(path))
        write.write()
        assertEquals(listOf("restored"), store.loadForBackup().map { it.id })
        write.rollback()
        assertFalse(Files.exists(path))
        write.rollback()
        assertFalse(Files.exists(path))
    }

    @Test
    fun `a later external edit blocks restore rollback and remains available`() {
        val path = directory.resolve("domain_lists.json")
        val store = FileDomainListStore(directory.toFile())
        store.save(listOf(DomainList("before", "Before", listOf("a.example"))))
        val write = store.prepareBackupWrite(listOf(DomainList("restored", "Restored", listOf("b.example"))))
        write.write()
        val external = """[{"id":"later","name":"Later","domains":["c.example"]}]""".toByteArray()
        Files.write(path, external)
        assertThrows(IOException::class.java) { write.rollback() }
        assertArrayEquals(external, Files.readAllBytes(path))
        assertEquals(listOf("later"), store.loadForBackup().map { it.id })
    }

    @Test
    fun `an interactive edit after preparation prevents a stale restore from writing`() {
        val store = FileSavedStrategyStore(directory.toFile())
        store.save(listOf(SavedStrategy(id = "before", command = "--before")))
        val write = store.prepareBackupWrite(listOf(SavedStrategy(id = "restored", command = "--restored")))
        store.save(listOf(SavedStrategy(id = "edited", command = "--edited")))
        assertThrows(IOException::class.java) { write.write() }
        write.rollback()
        assertEquals(listOf("edited"), store.loadForBackup().map { it.id })
    }
}
