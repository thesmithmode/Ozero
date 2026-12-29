package ru.ozero.desktop.vpn.windows.service

import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import ru.ozero.desktop.vpn.routing.RoutePlan
import ru.ozero.desktop.vpn.routing.WindowsDnsOwner
import ru.ozero.desktop.vpn.routing.WindowsDnsRecord
import ru.ozero.desktop.vpn.routing.WindowsDnsSnapshot
import ru.ozero.desktop.vpn.routing.validate

/** Encodes and validates the durable DNS recovery record formats. */
internal object WindowsDnsJournalCodec {
    fun write(out: DataOutputStream, record: WindowsDnsRecord) {
        out.writeInt(DNS_MODE_MAGIC)
        out.writeInt(record.owner.index)
        out.writeUTF(record.owner.guid)
        out.writeUTF(record.owner.name)
        writeList(out, record.previous.ipv4)
        writeList(out, record.previous.ipv6)
        writeList(out, record.desired.ipv4)
        writeList(out, record.desired.ipv6)
        out.writeByte(dnsModeBits(record.previous) or (dnsModeBits(record.desired) shl 2))
    }

    fun validateLegacy(input: DataInputStream) {
        require(input.readInt() > 0) { "Invalid legacy DNS interface" }
        readList(input)
        readList(input)
        require(input.available() == 0) { "Trailing legacy DNS journal data" }
    }

    fun read(bytes: ByteArray): WindowsDnsRecord {
        val input = DataInputStream(ByteArrayInputStream(bytes))
        val magic = input.readInt()
        require(magic == DNS_MODE_MAGIC || magic == DNS_OWNED_MAGIC) {
            "Legacy or invalid DNS journal lacks adapter ownership"
        }
        val index = input.readInt()
        val guid = input.readUTF()
        val name = input.readUTF()
        require(
            index > 0 &&
                guid == java.util.UUID.fromString(guid).toString() &&
                name.matches(Regex("(?i)ozero[A-Za-z0-9_.-]{0,9}")),
        ) { "Invalid Windows DNS recovery owner" }
        val previous = WindowsDnsSnapshot(readList(input), readList(input))
        val desired = WindowsDnsSnapshot(readList(input), readList(input))
        val modes = if (magic == DNS_MODE_MAGIC) input.readUnsignedByte().also { require(it in 0..15) } else null
        require(input.available() == 0) { "Trailing data in Windows DNS recovery journal" }
        fun withModes(snapshot: WindowsDnsSnapshot, mask: Int?): WindowsDnsSnapshot {
            val decoded = if (mask == null) {
                snapshot
            } else {
                snapshot.copy(ipv4Automatic = (mask and 1) != 0, ipv6Automatic = (mask and 2) != 0)
            }
            decoded.validate()
            return decoded
        }
        return WindowsDnsRecord(
            WindowsDnsOwner(index, guid, name), withModes(previous, modes), withModes(desired, modes?.ushr(2)),
            previousModeKnown = modes != null || (previous.ipv4.isEmpty() && previous.ipv6.isEmpty()),
        )
    }

    private fun dnsModeBits(snapshot: WindowsDnsSnapshot): Int =
        (if (snapshot.ipv4Automatic) 1 else 0) or (if (snapshot.ipv6Automatic) 2 else 0)

    private fun writeList(out: DataOutputStream, values: List<String>) {
        require(values.size <= RoutePlan.MAX_DNS_SERVERS) { "Too many journaled DNS addresses" }
        out.writeByte(values.size)
        values.forEach { value ->
            val bytes = value.toByteArray(Charsets.UTF_8)
            require(bytes.size <= 64 && '\u0000' !in value) { "Invalid journaled DNS address" }
            out.writeByte(bytes.size)
            out.write(bytes)
        }
    }

    private fun readList(input: DataInputStream): List<String> {
        val count = input.readUnsignedByte()
        require(count <= RoutePlan.MAX_DNS_SERVERS) { "Too many journaled DNS addresses" }
        return List(count) {
            val size = input.readUnsignedByte()
            require(size in 1..64) { "Invalid journaled DNS address length" }
            val bytes = ByteArray(size).also(input::readFully)
            val decoder = Charsets.UTF_8.newDecoder()
                .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
            decoder.decode(java.nio.ByteBuffer.wrap(bytes)).toString().also {
                require('\u0000' !in it) { "Invalid journaled DNS address" }
            }
        }
    }

    private const val DNS_MODE_MAGIC = 0x4f5a4433
    private const val DNS_OWNED_MAGIC = 0x4f5a4432
}
