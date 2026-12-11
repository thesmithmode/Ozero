package ru.ozero.commondns

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DnsMessageRecordMatrixTest {

    @Test
    fun `answer count with missing question section returns no records`() {
        val headerOnly = ByteArray(12).also { it[7] = 1 }

        assertTrue(DnsMessage.parseAAnswers(headerOnly).isEmpty())
        assertTrue(DnsMessage.parseAAAAAnswers(headerOnly).isEmpty())
    }

    @Test
    fun `A parser skips other record types and continues to a matching answer`() {
        val result = DnsMessage.parseAAnswers(
            response(
                Record(type = 28, rdata = ipv6(1)),
                Record(type = 1, rdata = byteArrayOf(192.toByte(), 0, 2, 9)),
            ),
        )

        assertEquals(listOf("192.0.2.9"), result)
    }

    @Test
    fun `AAAA parser skips A and malformed AAAA records before a valid record`() {
        val result = DnsMessage.parseAAAAAnswers(
            response(
                Record(type = 1, rdata = byteArrayOf(192.toByte(), 0, 2, 1)),
                Record(type = 28, rdata = ByteArray(15)),
                Record(type = 28, rdata = ipv6(2)),
            ),
        )

        assertEquals(listOf("2001:db8:0:0:0:0:0:2"), result)
    }

    private fun response(vararg records: Record): ByteArray = buildList<Byte> {
        addAll(
            byteArrayOf(
                0, 0, 0x81.toByte(), 0x80.toByte(), 0, 1,
                (records.size ushr 8).toByte(), records.size.toByte(), 0, 0, 0, 0,
            ).toList(),
        )
        addAll(
            byteArrayOf(
                7, 'e'.code.toByte(), 'x'.code.toByte(), 'a'.code.toByte(), 'm'.code.toByte(),
                'p'.code.toByte(), 'l'.code.toByte(), 'e'.code.toByte(), 3, 'c'.code.toByte(),
                'o'.code.toByte(), 'm'.code.toByte(), 0, 0, 1, 0, 1,
            ).toList(),
        )
        records.forEach { record ->
            addAll(byteArrayOf(0xC0.toByte(), 0x0C).toList())
            addAll(byteArrayOf(0, record.type.toByte(), 0, 1, 0, 0, 0, 60).toList())
            add((record.rdata.size ushr 8).toByte())
            add(record.rdata.size.toByte())
            addAll(record.rdata.toList())
        }
    }.toByteArray()

    private fun ipv6(lastWord: Int): ByteArray = byteArrayOf(
        0x20, 0x01, 0x0d, 0xb8.toByte(),
        0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, lastWord.toByte(),
    )

    private data class Record(val type: Int, val rdata: ByteArray)
}
