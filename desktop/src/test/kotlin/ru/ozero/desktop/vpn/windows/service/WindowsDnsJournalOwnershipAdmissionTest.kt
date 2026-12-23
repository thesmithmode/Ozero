package ru.ozero.desktop.vpn.windows.service

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.vpn.routing.WindowsDnsBackend
import ru.ozero.desktop.vpn.routing.WindowsDnsOwner
import ru.ozero.desktop.vpn.routing.WindowsDnsRecord
import ru.ozero.desktop.vpn.routing.WindowsDnsSnapshot
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path

internal class WindowsDnsJournalOwnershipAdmissionTest {
    @TempDir
    lateinit var directory: Path

    private val owner = WindowsDnsOwner(17, "abcdef01-0000-0000-0000-000000000001", "ozeroTest")
    private val automatic = WindowsDnsSnapshot(emptyList(), emptyList())
    private val desired = WindowsDnsSnapshot(listOf("192.0.2.53"), emptyList())
    private val record = WindowsDnsRecord(owner, automatic, desired)
    private val file get() = directory.resolve("dns-recovery.bin")

    @Test
    fun `journal does not accept a noncanonical owner or unknown previous assignment mode`() {
        val journal = WindowsNetworkServiceJournal(directory)
        val invalid =
            listOf(
                record.copy(owner = owner.copy(guid = owner.guid.uppercase())),
                record.copy(previousModeKnown = false),
            )
        invalid.forEach {
            assertThrows(IllegalArgumentException::class.java) { journal.recordOwned(it) }
            assertFalse(Files.exists(file))
        }
    }

    @Test
    fun `old owned journal with no recorded addresses restores empty automatic DNS`() {
        val journal = WindowsNetworkServiceJournal(directory)
        journal.recordOwned(record)
        val legacy = Files.readAllBytes(file).let { it.copyOf(it.size - 1) }
        ByteBuffer.wrap(legacy).putInt(0x4f5a4432)
        Files.write(file, legacy)
        var restored = 0
        val backend =
            object : WindowsDnsBackend {
                override fun isGone(owner: WindowsDnsOwner): Boolean = false

                override fun restore(record: WindowsDnsRecord) {
                    restored++
                    assertEquals(this@WindowsDnsJournalOwnershipAdmissionTest.owner, record.owner)
                    assertEquals(automatic, record.previous)
                }

                override fun snapshot(interfaceIndex: Int): WindowsDnsSnapshot = automatic
            }
        journal.recover(backend)
        assertEquals(1, restored)
        assertFalse(Files.exists(file))
    }

    @Test
    fun `old owned journal with only effective IPv6 DNS cannot infer assignment mode`() {
        val journal = WindowsNetworkServiceJournal(directory)
        journal.recordOwned(record.copy(previous = automatic.copy(ipv6 = listOf("2001:db8::53"))))
        val legacy = Files.readAllBytes(file).let { it.copyOf(it.size - 1) }
        ByteBuffer.wrap(legacy).putInt(0x4f5a4432)
        Files.write(file, legacy)
        val backend =
            object : WindowsDnsBackend {
                override fun isGone(owner: WindowsDnsOwner): Boolean = false

                override fun restore(record: WindowsDnsRecord): Unit = error("Unsafe DNS change")

                override fun snapshot(interfaceIndex: Int): WindowsDnsSnapshot = error("Unexpected DNS read")
            }
        assertThrows(IllegalStateException::class.java) { journal.recover(backend) }
        assertArrayEquals(legacy, Files.readAllBytes(file))
    }
}
