package ru.ozero.desktop.vpn.windows.service

import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.vpn.routing.RoutePlan
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.nio.charset.CharacterCodingException
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import ru.ozero.desktop.vpn.routing.WindowsDnsBackend
import ru.ozero.desktop.vpn.routing.WindowsDnsSnapshot

class WindowsNetworkServiceJournalMalformedLeaseTest {
    @TempDir
    lateinit var temp: Path

    @Test
    fun `lease journal rejects invalid magic state owner length operation and truncation`() {
        val journal = WindowsNetworkServiceJournal(temp)
        val leaseId = UUID.randomUUID()
        val payload = WindowsNetworkBrokerProtocol.encode(
            WindowsNetworkBrokerProtocol.Request.Start(UUID.randomUUID(), leaseId, plan()),
        )
        val validRecord = record(LEASE_MAGIC, 1, OWNER_SID, payload)
        val stopPayload = WindowsNetworkBrokerProtocol.encode(
            WindowsNetworkBrokerProtocol.Request.Stop(UUID.randomUUID(), leaseId),
        )

        assertRejected(journal, leaseId, validRecord.copyOf().also { it[0] = 0 })
        assertRejected(journal, leaseId, validRecord.copyOf().also { it[4] = 3 })
        assertRejected(journal, leaseId, record(LEASE_MAGIC, 1, "not-a-sid", payload))
        assertRejected(journal, leaseId, record(LEASE_MAGIC, 1, OWNER_SID, stopPayload))
        assertRejected(journal, leaseId, record(LEASE_MAGIC, 1, OWNER_SID, byteArrayOf(1, 2, 3), declaredLength = 0))
        assertRejected(journal, leaseId, record(LEASE_MAGIC, 1, OWNER_SID, payload, declaredLength = -1))
        assertRejected(
            journal,
            leaseId,
            record(
                LEASE_MAGIC,
                1,
                OWNER_SID,
                payload,
                declaredLength = WindowsNetworkBrokerProtocol.MAX_FRAME_BYTES + 1,
            ),
        )
        assertRejected(journal, leaseId, validRecord + byteArrayOf(0))

        val truncated = validRecord.copyOf(validRecord.size - 1)
        Files.write(temp.resolve("network-lease.bin"), truncated)
        assertThrows(EOFException::class.java) { journal.markActive(leaseId) }
        assertTrue(Files.readAllBytes(temp.resolve("network-lease.bin")).contentEquals(truncated))
    }

    @Test
    fun `lease journal rejects empty oversized directory and symbolic link paths`() {
        val journal = WindowsNetworkServiceJournal(temp)
        val file = temp.resolve("network-lease.bin")

        Files.write(file, byteArrayOf())
        assertThrows(IllegalArgumentException::class.java) { journal.markActive(UUID.randomUUID()) }
        Files.write(file, ByteArray(128 * 1024 + 1))
        assertThrows(IllegalArgumentException::class.java) { journal.markActive(UUID.randomUUID()) }
        Files.delete(file)
        Files.createDirectory(file)
        assertThrows(IllegalArgumentException::class.java) { journal.markActive(UUID.randomUUID()) }
        Files.delete(file)

        val target = temp.resolve("journal-target")
        Files.write(target, byteArrayOf(1))
        val symlinkCreated = runCatching { Files.createSymbolicLink(file, target.fileName) }.isSuccess
        if (symlinkCreated) {
            assertThrows(IllegalArgumentException::class.java) { journal.markActive(UUID.randomUUID()) }
        }
    }

    @Test
    fun `DNS journal rejects invalid list bounds UTF8 and truncation without calling backend`() {
        val journal = WindowsNetworkServiceJournal(temp)
        val backend = object : WindowsDnsBackend {
            override fun owner(interfaceIndex: Int, expectedName: String) =
                ru.ozero.desktop.vpn.routing.WindowsDnsOwner(
                    interfaceIndex,
                    "00000000-0000-0000-0000-000000000001",
                    expectedName,
                )

            override fun snapshot(interfaceIndex: Int) = error("malformed records must not query DNS")
            override fun set(interfaceIndex: Int, ipv4: List<String>, ipv6: List<String>) =
                error("malformed records must not change DNS")
        }
        val invalidCount = dnsRecord(0xff, 0, byteArrayOf())
        assertDnsRejected(journal, backend, invalidCount, IllegalArgumentException::class.java)
        assertDnsRejected(
            journal,
            backend,
            dnsRecord(1, 1, byteArrayOf('1'.code.toByte()), magic = DNS_MAGIC xor 1),
            IllegalArgumentException::class.java,
        )
        assertDnsRejected(
            journal,
            backend,
            dnsRecord(0, 0, byteArrayOf(), interfaceIndex = 0),
            IllegalArgumentException::class.java,
        )
        val invalidLength = dnsRecord(1, 0, byteArrayOf())
        assertDnsRejected(journal, backend, invalidLength, IllegalArgumentException::class.java)
        assertDnsRejected(journal, backend, dnsRecord(1, 1, byteArrayOf(0)), IllegalArgumentException::class.java)
        val invalidUtf8 = dnsRecord(1, 1, byteArrayOf(0xff.toByte()))
        assertDnsRejected(journal, backend, invalidUtf8, CharacterCodingException::class.java)
        val truncated = dnsRecord(1, 3, byteArrayOf(0x31))
        assertDnsRejected(journal, backend, truncated, EOFException::class.java)
    }

    @Test
    fun `atomic journal writer refuses a symlink target without changing it or leaving temporary files`() {
        val journal = WindowsNetworkServiceJournal(temp)
        val target = temp.resolve("outside-target")
        val link = temp.resolve("dns-recovery.bin")
        val protectedContents = "do not replace"
        Files.writeString(target, protectedContents)
        if (runCatching { Files.createSymbolicLink(link, target.fileName) }.isFailure) return

        assertThrows(IllegalArgumentException::class.java) {
            journal.recordTestDns(7, WindowsDnsSnapshot(listOf("1.1.1.1"), emptyList()))
        }

        assertTrue(Files.isSymbolicLink(link))
        assertTrue(Files.readString(target) == protectedContents)
        val leftovers = Files.list(temp).use { paths ->
            paths.map { it.fileName.toString() }.filter { it.endsWith(".tmp") }.toList()
        }
        assertTrue(leftovers.isEmpty())
    }

    @Test
    fun `failed journal serialization preserves previous record and deletes temporary file`() {
        val journal = WindowsNetworkServiceJournal(temp)
        val file = temp.resolve("dns-recovery.bin")
        journal.recordTestDns(7, WindowsDnsSnapshot(listOf("1.1.1.1"), listOf("2606:4700::1111")))
        val previousRecord = Files.readAllBytes(file)

        assertThrows(IllegalArgumentException::class.java) {
            journal.recordTestDns(7, WindowsDnsSnapshot(listOf("x".repeat(65)), emptyList()))
        }

        assertTrue(Files.readAllBytes(file).contentEquals(previousRecord))
        val leftovers = Files.list(temp).use { paths ->
            paths.map { it.fileName.toString() }.filter { it.endsWith(".tmp") }.toList()
        }
        assertTrue(leftovers.isEmpty())
    }

    private fun assertDnsRejected(
        journal: WindowsNetworkServiceJournal,
        backend: WindowsDnsBackend,
        bytes: ByteArray,
        failureType: Class<out Throwable>,
    ) {
        val file = temp.resolve("dns-recovery.bin")
        Files.write(file, bytes)
        assertThrows(failureType) { journal.recover(backend) }
        assertTrue(Files.readAllBytes(file).contentEquals(bytes))
    }

    private fun dnsRecord(
        ipv4Count: Int,
        addressLength: Int,
        address: ByteArray,
        magic: Int = DNS_MAGIC,
        interfaceIndex: Int = 7,
    ): ByteArray =
        ByteArrayOutputStream().use { buffer ->
            DataOutputStream(buffer).use { output ->
                output.writeInt(magic)
                output.writeInt(interfaceIndex)
                output.writeByte(ipv4Count)
                if (ipv4Count == 1) {
                    output.writeByte(addressLength)
                    output.write(address)
                }
                output.writeByte(0)
            }
            buffer.toByteArray()
        }

    private fun assertRejected(journal: WindowsNetworkServiceJournal, leaseId: UUID, bytes: ByteArray) {
        val file = temp.resolve("network-lease.bin")
        Files.write(file, bytes)
        assertThrows(IllegalArgumentException::class.java) { journal.markActive(leaseId) }
        assertTrue(Files.readAllBytes(file).contentEquals(bytes))
    }

    private fun record(
        magic: Int,
        state: Int,
        ownerSid: String,
        payload: ByteArray,
        declaredLength: Int = payload.size,
    ): ByteArray = ByteArrayOutputStream().use { buffer ->
        DataOutputStream(buffer).use { output ->
            output.writeInt(magic)
            output.writeByte(state)
            output.writeUTF(ownerSid)
            output.writeInt(declaredLength)
            output.write(payload)
        }
        buffer.toByteArray()
    }

    private fun plan() = RoutePlan(
        interfaceName = RoutePlan.FPTN_WINDOWS_INTERFACE,
        fwmark = null,
        tunnelRoutes = listOf("0.0.0.0/0"),
        bypassRoutes = listOf("198.51.100.8/32"),
    )

    private companion object {
        const val LEASE_MAGIC = 0x4f5a4c31
        const val DNS_MAGIC = 0x4f5a4431
        const val OWNER_SID = "S-1-5-21-1-2-3-1001"
    }
}
