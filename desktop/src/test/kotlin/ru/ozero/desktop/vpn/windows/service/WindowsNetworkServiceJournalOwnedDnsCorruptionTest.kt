package ru.ozero.desktop.vpn.windows.service

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.vpn.routing.RoutePlan
import ru.ozero.desktop.vpn.routing.WindowsDnsBackend
import ru.ozero.desktop.vpn.routing.WindowsDnsOwner
import ru.ozero.desktop.vpn.routing.WindowsDnsRecord
import ru.ozero.desktop.vpn.routing.WindowsDnsSnapshot

class WindowsNetworkServiceJournalOwnedDnsCorruptionTest {
    @TempDir
    lateinit var temp: Path

    private val owner = WindowsDnsOwner(17, "00000000-0000-0000-0000-000000000001", "Ozero1")
    private val previous = WindowsDnsSnapshot(listOf("192.0.2.53"), listOf("2001:db8::53"))
    private val desired = WindowsDnsSnapshot(listOf("198.51.100.53"), emptyList())

    @Test
    fun `invalid ownership and address families never create a recovery record`() {
        val journal = WindowsNetworkServiceJournal(temp)
        val record = WindowsDnsRecord(owner, previous, desired)
        val invalid = listOf(
            record.copy(owner = owner.copy(index = 0)),
            record.copy(owner = owner.copy(name = "Ethernet")),
            record.copy(owner = owner.copy(guid = "not-a-guid")),
            record.copy(previous = previous.copy(ipv4 = listOf("2001:db8::1"))),
            record.copy(desired = desired.copy(ipv6 = listOf("192.0.2.1"))),
            record.copy(desired = desired.copy(ipv4 = List(RoutePlan.MAX_DNS_SERVERS + 1) { "192.0.2.1" })),
        )
        invalid.forEach { bad ->
            assertThrows(IllegalArgumentException::class.java) { journal.recordOwned(bad) }
            Files.list(temp).use { assertTrue(it.findAny().isEmpty) }
        }
    }

    @Test
    fun `corrupted owned records cannot reach adapter or replace the journal`() {
        val file = temp.resolve("dns-recovery.bin")
        val journal = WindowsNetworkServiceJournal(temp)
        var calls = 0
        val backend = object : WindowsDnsBackend {
            override fun isGone(owner: WindowsDnsOwner): Boolean {
                calls++
                return false
            }
            override fun snapshot(interfaceIndex: Int): WindowsDnsSnapshot {
                calls++
                return previous
            }
            override fun set(interfaceIndex: Int, ipv4: List<String>, ipv6: List<String>) {
                calls++
            }
        }
        fun encoded(
            index: Int = 17,
            guid: String = owner.guid,
            name: String = owner.name,
            slot: Int = 0,
            address: String = "192.0.2.53",
        ): ByteArray =
            ByteArrayOutputStream().use { buffer ->
                DataOutputStream(buffer).use { out ->
                    out.writeInt(0x4f5a4432)
                    out.writeInt(index)
                    out.writeUTF(guid)
                    out.writeUTF(name)
                    repeat(4) { i ->
                        if (i == slot) {
                            val bytes = address.toByteArray(Charsets.UTF_8)
                            out.writeByte(1)
                            out.writeByte(bytes.size)
                            out.write(bytes)
                        } else {
                            out.writeByte(0)
                        }
                    }
                }
                buffer.toByteArray()
            }
        val valid = encoded()
        val invalid = listOf(
            encoded(index = 0), encoded(guid = "bad"), encoded(name = "Ethernet"),
            encoded(slot = 0, address = "2001:db8::53"),
            encoded(slot = 1, address = "192.0.2.53"),
            encoded(slot = 2, address = "2001:db8::53"),
            encoded(slot = 3, address = "192.0.2.53"),
            valid + byteArrayOf(0),
        )
        invalid.forEach { bytes ->
            Files.write(file, bytes)
            assertThrows(IllegalArgumentException::class.java) { journal.recover(backend) }
            assertTrue(bytes.contentEquals(Files.readAllBytes(file)))
        }
        assertEquals(0, calls)
        // V2 stored effective addresses, not whether DHCP supplied them. Do not guess on recovery.
        Files.write(file, valid)
        assertThrows(IllegalStateException::class.java) { journal.recover(backend) }
        assertTrue(valid.contentEquals(Files.readAllBytes(file)))
        assertEquals(1, calls) // exact adapter existence only; no DNS mutation
    }

    @Test
    fun `malformed legacy records are retained instead of archived or restored`() {
        val journal = WindowsNetworkServiceJournal(temp)
        val file = temp.resolve("dns-recovery.bin")
        val backend = object : WindowsDnsBackend {
            override fun isGone(owner: WindowsDnsOwner): Boolean = error("Unexpected adapter lookup")
            override fun snapshot(interfaceIndex: Int): WindowsDnsSnapshot = error("Unexpected DNS read")
        }
        fun legacy(index: Int, lists: ByteArray): ByteArray = ByteArrayOutputStream().use { buffer ->
            DataOutputStream(buffer).use { out ->
                out.writeInt(0x4f5a4431)
                out.writeInt(index)
                out.write(lists)
            }
            buffer.toByteArray()
        }
        val invalid = listOf(
            legacy(0, byteArrayOf(0, 0)),
            legacy(17, byteArrayOf(0, 0, 1)),
            legacy(17, byteArrayOf(0xff.toByte(), 0)),
            legacy(17, byteArrayOf(1, 0, 0)),
        )
        invalid.forEach { bytes ->
            Files.write(file, bytes)
            assertThrows(IllegalArgumentException::class.java) { journal.recover(backend) }
            assertTrue(bytes.contentEquals(Files.readAllBytes(file)))
            Files.list(temp).use { assertEquals(1L, it.count()) }
        }
    }

    @Test
    fun `missing owned adapter clears journal without touching a reused interface index`() {
        val journal = WindowsNetworkServiceJournal(temp)
        val file = temp.resolve("dns-recovery.bin")
        journal.recordOwned(WindowsDnsRecord(owner, previous, desired))
        var lookups = 0
        val backend = object : WindowsDnsBackend {
            override fun isGone(owner: WindowsDnsOwner): Boolean {
                lookups++
                assertEquals(this@WindowsNetworkServiceJournalOwnedDnsCorruptionTest.owner, owner)
                return true
            }
            override fun snapshot(interfaceIndex: Int): WindowsDnsSnapshot =
                error("Index may belong to another adapter")
            override fun restore(record: WindowsDnsRecord): Unit = error("Index may belong to another adapter")
        }

        journal.recover(backend)

        assertEquals(1, lookups)
        assertFalse(Files.exists(file))
    }

    @Test
    fun `failed identity lookup retains exact ownership record for a later recovery`() {
        val journal = WindowsNetworkServiceJournal(temp)
        val file = temp.resolve("dns-recovery.bin")
        journal.recordOwned(WindowsDnsRecord(owner, previous, desired))
        val original = Files.readAllBytes(file)
        val failure = IllegalStateException("identity unavailable")
        val backend = object : WindowsDnsBackend {
            override fun isGone(owner: WindowsDnsOwner): Boolean = throw failure
            override fun snapshot(interfaceIndex: Int): WindowsDnsSnapshot = error("Unexpected DNS read")
        }

        assertEquals(failure, assertThrows(IllegalStateException::class.java) { journal.recover(backend) })
        assertTrue(original.contentEquals(Files.readAllBytes(file)))
    }

    @Test
    fun `invalid or missing assignment mode retains the journal without adapter access`() {
        val journal = WindowsNetworkServiceJournal(temp)
        val file = temp.resolve("dns-recovery.bin")
        journal.recordOwned(WindowsDnsRecord(owner, previous, desired))
        val original = Files.readAllBytes(file)
        val backend = object : WindowsDnsBackend {
            override fun isGone(owner: WindowsDnsOwner): Boolean = error("Unexpected adapter lookup")
            override fun snapshot(interfaceIndex: Int): WindowsDnsSnapshot = error("Unexpected DNS read")
        }

        val invalidMode = original.copyOf().apply { this[lastIndex] = 16 }
        Files.write(file, invalidMode)
        assertThrows(IllegalArgumentException::class.java) { journal.recover(backend) }
        assertTrue(invalidMode.contentEquals(Files.readAllBytes(file)))

        val truncated = original.copyOf(original.size - 1)
        Files.write(file, truncated)
        assertThrows(EOFException::class.java) { journal.recover(backend) }
        assertTrue(truncated.contentEquals(Files.readAllBytes(file)))
    }
}
