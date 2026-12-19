package ru.ozero.desktop.vpn.routing

import java.net.InetAddress
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class DnsMessageBoundaryTest {
    @Test
    fun `query normalizes valid names and rejects unsupported host and transaction boundaries`() {
        val normalized = DnsMessage.query("Proxy-9.Example.", A_TYPE, MAX_TRANSACTION_ID)
        assertEquals(
            DnsMessage.query("proxy-9.example", A_TYPE, MAX_TRANSACTION_ID).toList(),
            normalized.toList(),
        )
        DnsMessage.query("${"a".repeat(63)}.example", AAAA_TYPE, 0)
        val longestValidName = listOf("a".repeat(63), "b".repeat(63), "c".repeat(63), "d".repeat(61))
            .joinToString(".")
        DnsMessage.query(longestValidName, A_TYPE, 0)

        val invalidQueries = listOf(
            "unsupported query type" to { DnsMessage.query("proxy.example", 15, 1) },
            "negative transaction ID" to { DnsMessage.query("proxy.example", A_TYPE, -1) },
            "oversized transaction ID" to { DnsMessage.query("proxy.example", A_TYPE, MAX_TRANSACTION_ID + 1) },
            "empty hostname" to { DnsMessage.query("", A_TYPE, 1) },
            "empty hostname label" to { DnsMessage.query("proxy..example", A_TYPE, 1) },
            "overlong hostname label" to { DnsMessage.query("${"a".repeat(64)}.example", A_TYPE, 1) },
            "overlong full hostname" to {
                DnsMessage.query(
                    listOf("a".repeat(63), "b".repeat(63), "c".repeat(63), "d".repeat(62)).joinToString("."),
                    A_TYPE,
                    1,
                )
            },
            "leading hyphen" to { DnsMessage.query("-proxy.example", A_TYPE, 1) },
            "trailing hyphen" to { DnsMessage.query("proxy-.example", A_TYPE, 1) },
            "non-ASCII hostname" to { DnsMessage.query("pröxy.example", A_TYPE, 1) },
            "unsupported hostname punctuation" to { DnsMessage.query("proxy_name.example", A_TYPE, 1) },
        )

        invalidQueries.forEach { (description, query) ->
            assertThrows(IllegalArgumentException::class.java, { query() }, description)
        }
    }

    @Test
    fun `addresses accepts valid IPv4 and rejects malformed response boundaries`() {
        val query = DnsMessage.query(HOSTNAME, A_TYPE, TRANSACTION_ID)
        val validResponse = response(query, A_TYPE, byteArrayOf(192.toByte(), 0, 2, 19))

        assertEquals(
            listOf("192.0.2.19"),
            DnsMessage.addresses(validResponse, HOSTNAME, A_TYPE, TRANSACTION_ID)
                .map(InetAddress::getHostAddress),
        )

        val pointerResponseOffset = query.size
        val invalidResponses = listOf(
            "transaction ID mismatch" to validResponse.copyOf().apply { this[1] = (this[1].toInt() xor 1).toByte() },
            "not a DNS response" to validResponse.copyOf().apply { this[2] = (this[2].toInt() and 0x7f).toByte() },
            "unsupported opcode" to validResponse.copyOf().apply { this[2] = (this[2].toInt() or 0x08).toByte() },
            "truncated response flag" to validResponse.copyOf().apply { this[2] = (this[2].toInt() or 0x02).toByte() },
            "DNS error response" to validResponse.copyOf().apply { this[3] = (this[3].toInt() or 0x03).toByte() },
            "missing question" to validResponse.copyOf().apply { this[5] = 0 },
            "too many records" to validResponse.copyOf().apply {
                this[6] = 1
                this[7] = 1
            },
            "mismatched question name" to validResponse.copyOf().apply { this[13] = 'x'.code.toByte() },
            "single label containing a literal dot" to validResponse.copyOf().apply {
                this[DNS_HEADER_SIZE] = HOSTNAME.length.toByte()
                this[DNS_HEADER_SIZE + 1 + HOSTNAME.indexOf('.')] = '.'.code.toByte()
            },
            "truncated question label" to validResponse.copyOf().apply { this[12] = 63 },
            "unsupported question label type" to validResponse.copyOf().apply { this[12] = 0x40 },
            "question pointer loop" to validResponse.copyOf().apply {
                this[12] = 0xc0.toByte()
                this[13] = 12
            },
            "question pointer outside the message" to
                validResponse.copyOf().apply {
                    this[12] = 0xc0.toByte()
                    this[13] = 127
                },
            "non-text question label" to validResponse.copyOf().apply { this[13] = 0x20 },
            "truncated record name pointer" to validResponse.copyOfRange(0, pointerResponseOffset + 1),
            "record pointer outside the message" to validResponse.copyOf().apply {
                this[pointerResponseOffset + 1] = 127
            },
            "truncated record data" to validResponse.copyOf().apply {
                this[pointerResponseOffset + 11] = 5
            },
            "invalid IPv4 record length" to validResponse.copyOfRange(0, validResponse.lastIndex).apply {
                this[pointerResponseOffset + 11] = 3
            },
            "trailing response bytes" to validResponse + byteArrayOf(0),
        )

        invalidResponses.forEach { (description, packet) ->
            assertThrows(IllegalArgumentException::class.java, {
                DnsMessage.addresses(packet, HOSTNAME, A_TYPE, TRANSACTION_ID)
            }, description)
        }

        assertThrows(IllegalArgumentException::class.java, {
            DnsMessage.addresses(validResponse, "different.example", A_TYPE, TRANSACTION_ID)
        }, "question hostname must match the request")
        assertThrows(IllegalArgumentException::class.java, {
            DnsMessage.addresses(validResponse, HOSTNAME, AAAA_TYPE, TRANSACTION_ID)
        }, "question type must match the request")
        assertThrows(IllegalArgumentException::class.java, {
            DnsMessage.addresses(validResponse, HOSTNAME, A_TYPE, TRANSACTION_ID + 1)
        }, "expected transaction ID must match the response")
    }

    @Test
    fun `IPv4 mapped AAAA records cannot contribute IPv4 bypass addresses`() {
        val query = DnsMessage.query(HOSTNAME, AAAA_TYPE, TRANSACTION_ID)
        val mapped = ByteArray(10) + byteArrayOf(-1, -1, 192.toByte(), 0, 2, 7)
        val packet = response(query, AAAA_TYPE, mapped)

        assertThrows(IllegalArgumentException::class.java) {
            DnsMessage.addresses(packet, HOSTNAME, AAAA_TYPE, TRANSACTION_ID)
        }
    }

    @Test
    fun `addresses accepts valid IPv6 records`() {
        val query = DnsMessage.query(HOSTNAME, AAAA_TYPE, TRANSACTION_ID)
        val address = byteArrayOf(
            0x20, 0x01, 0x0d, 0xb8.toByte(), 0, 0, 0, 0,
            0, 0, 0, 0, 0, 0, 0, 0x19,
        )
        val packet = response(query, AAAA_TYPE, address)

        assertEquals(
            listOf("2001:db8:0:0:0:0:0:19"),
            DnsMessage.addresses(packet, HOSTNAME, AAAA_TYPE, TRANSACTION_ID)
                .map(InetAddress::getHostAddress),
        )
    }

    private fun response(query: ByteArray, type: Int, address: ByteArray): ByteArray {
        val question = query.copyOfRange(DNS_HEADER_SIZE, query.size)
        val answer = byteArrayOf(
            0xc0.toByte(), 0x0c,
            0, type.toByte(),
            0, 1,
            0, 0, 0, 60,
            (address.size ushr 8).toByte(), address.size.toByte(),
        ) + address
        val header = byteArrayOf(
            query[0], query[1],
            0x81.toByte(), 0x80.toByte(),
            0, 1,
            0, 1,
            0, 0,
            0, 0,
        )
        return header + question + answer
    }

    private companion object {
        const val DNS_HEADER_SIZE = 12
        const val A_TYPE = DnsMessage.A_TYPE
        const val AAAA_TYPE = DnsMessage.AAAA_TYPE
        const val TRANSACTION_ID = 0x4f5a
        const val MAX_TRANSACTION_ID = 0xffff
        const val HOSTNAME = "proxy.example"
    }
}
