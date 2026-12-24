package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.DesktopBackupRecoveryJournal.Snapshot
import ru.ozero.desktop.settings.DesktopPrivateFiles
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path

class DesktopBackupJournalIntegrityTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `malformed rollback records neither restore any destination nor discard the journal`() {
        val journal = directory.resolve("rollback.bin")
        val reader = DesktopBackupRecoveryJournal(journal) { _, _ -> error("Invalid journal must not restore a store") }
        reader.record(listOf(Snapshot(DesktopBackupStoreKey.WARP, byteArrayOf(1, 2, 3))))
        val valid = Files.readAllBytes(journal)
        val entry = valid.copyOfRange(HEADER_BYTES, valid.size)

        val damaged = mapOf(
            "magic" to valid.withIntAt(0, 0),
            "version" to valid.withIntAt(4, 2),
            "empty entries" to valid.withIntAt(8, 0),
            "too many entries" to valid.withIntAt(8, DesktopBackupStoreKey.entries.size + 1),
            "unknown key" to malformedEntry("UNKNOWN", 0),
            "duplicate key" to valid.withIntAt(8, 2) + entry,
            "negative length" to malformedEntry("WARP", -2),
            "oversize length" to malformedEntry("WARP", MAX_ENTRY_BYTES + 1),
            "truncated bytes" to valid.copyOf(valid.size - 33),
            "truncated checksum" to valid.copyOf(valid.size - 1),
            "trailing data" to valid + byteArrayOf(0),
        )
        damaged.forEach { (name, bytes) ->
            Files.write(journal, bytes)
            assertThrows(IOException::class.java, { reader.recoverIfPresent() }, name)
            assertArrayEquals(bytes, Files.readAllBytes(journal), name)
        }
        // A partially parsed earlier entry is not applied if the following entry is invalid.
        reader.record(listOf(Snapshot(DesktopBackupStoreKey.ROUTING, null)))
        val absent = Files.readAllBytes(journal)
        val invalidFollowingEntry = absent.withIntAt(8, 2) + entry.copyOf(entry.size - 1)
        Files.write(journal, invalidFollowingEntry)
        assertThrows(IOException::class.java) { reader.recoverIfPresent() }
        assertArrayEquals(invalidFollowingEntry, Files.readAllBytes(journal))
    }

    @Test
    fun `failed journal updates keep the previously durable generation and retire only the stage`() {
        val journal = directory.resolve("rollback.bin")
        val restored = mutableListOf<Pair<DesktopBackupStoreKey, List<Byte>?>>()
        val writer = DesktopBackupRecoveryJournal(journal) { key, bytes -> restored += key to bytes?.toList() }
        val original = Snapshot(DesktopBackupStoreKey.WARP, byteArrayOf(1, 2, 3))
        writer.record(listOf(original))
        val durable = Files.readAllBytes(journal)
        assertThrows(IOException::class.java) { writer.begin() }

        val tooLarge = ByteArray(MAX_ENTRY_BYTES + 1)
        val rejected = listOf(
            emptyList(),
            listOf(original, original),
            listOf(Snapshot(DesktopBackupStoreKey.FPTN, tooLarge)),
            listOf(
                Snapshot(DesktopBackupStoreKey.GFVPN, tooLarge),
                Snapshot(DesktopBackupStoreKey.SUBSCRIPTIONS, tooLarge),
                Snapshot(DesktopBackupStoreKey.SINGBOX, tooLarge),
            ),
        )
        rejected.forEach { snapshots ->
            assertThrows(IllegalArgumentException::class.java) { writer.record(snapshots) }
            assertArrayEquals(durable, Files.readAllBytes(journal))
            assertTrue(Files.notExists(directory.resolve(".rollback.bin.stage")))
        }
        writer.recoverIfPresent()
        assertEquals(listOf(DesktopBackupStoreKey.WARP to listOf<Byte>(1, 2, 3)), restored)
        assertTrue(Files.notExists(journal))
    }

    @Test
    fun `recovery distinguishes missing and empty data and restores all entries in reverse mutation order`() {
        val journal = directory.resolve("rollback.bin")
        val keys = DesktopBackupStoreKey.entries
        val destinations = keys.associateWith { directory.resolve("store-${it.name.lowercase()}") }
        val originals = keys.mapIndexed { index, key ->
            Snapshot(
                key,
                when (index % 3) {
                    0 -> null
                    1 -> byteArrayOf()
                    else -> byteArrayOf(index.toByte(), 0, 42)
                }
            )
        }
        originals.forEach { snapshot ->
            Files.writeString(destinations.getValue(snapshot.key), "changed")
        }
        val restored = mutableListOf<DesktopBackupStoreKey>()
        val reader = DesktopBackupRecoveryJournal(journal) { key, bytes ->
            val file = destinations.getValue(key)
            restored += key
            if (bytes == null) Files.deleteIfExists(file) else Files.write(file, bytes)
        }
        reader.record(originals)
        reader.recoverIfPresent()
        assertEquals(keys.reversed(), restored)
        originals.forEach { snapshot ->
            val file = destinations.getValue(snapshot.key)
            if (snapshot.original == null) {
                assertTrue(Files.notExists(file))
            } else {
                assertArrayEquals(snapshot.original, Files.readAllBytes(file))
            }
        }
        assertFalse(Files.exists(journal))
        reader.recoverIfPresent()
        assertEquals(keys.reversed(), restored)
    }

    @Test
    fun `abandoned private stage is removed without recovery and unexpected path types are retained`() {
        val journal = directory.resolve("rollback.bin")
        val staged = directory.resolve(".rollback.bin.stage")
        val reader = DesktopBackupRecoveryJournal(journal) { _, _ -> error("No durable journal to restore") }

        DesktopPrivateFiles.create(staged)
        DesktopPrivateFiles.secureOwnedFile(staged)
        Files.writeString(staged, "incomplete")
        reader.recoverIfPresent()
        assertTrue(Files.notExists(staged))
        assertTrue(Files.notExists(journal))

        Files.createDirectory(staged)
        val stageContents = Files.writeString(staged.resolve("unrelated"), "keep stage contents")
        assertThrows(IOException::class.java) { reader.begin() }
        assertThrows(IOException::class.java) { reader.recoverIfPresent() }
        assertEquals("keep stage contents", Files.readString(stageContents))
        Files.delete(stageContents)
        Files.delete(staged)

        Files.createDirectory(journal)
        val contents = Files.writeString(journal.resolve("unrelated"), "keep existing directory")
        assertThrows(IOException::class.java) { reader.clear() }
        assertThrows(IOException::class.java) { reader.recoverIfPresent() }
        assertEquals("keep existing directory", Files.readString(contents))
    }

    private fun ByteArray.withIntAt(offset: Int, value: Int): ByteArray =
        copyOf().also { ByteBuffer.wrap(it).putInt(offset, value) }

    private fun malformedEntry(key: String, length: Int): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use {
            it.writeInt(JOURNAL_MAGIC)
            it.writeInt(1)
            it.writeInt(1)
            it.writeUTF(key)
            it.writeInt(length)
        }
        return bytes.toByteArray()
    }

    private companion object {
        const val HEADER_BYTES = 12
        const val JOURNAL_MAGIC = 0x4f5a4252
        const val MAX_ENTRY_BYTES = 16 * 1024 * 1024
    }
}
