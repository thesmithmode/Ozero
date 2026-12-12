package ru.ozero.commondns

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class DnsRecordRecoveryTest {
    private val v4 = byteArrayOf(192.toByte(), 0, 2, 1)
    private val v6 = byteArrayOf(32, 1, 13, 184.toByte()) + ByteArray(11) + byteArrayOf(1)
    private val question = DnsMessage.buildAQuery("example.org").apply { this[7] = 4 }
    private val pointer = byteArrayOf(192.toByte(), 12)

    private fun record(type: Int, bytes: ByteArray, name: ByteArray = pointer) =
        name + byteArrayOf(0, type.toByte(), 0, 1, 0, 0, 0, 30, 0, bytes.size.toByte()) + bytes

    @Test
    fun everyIncompleteTailPreservesOnlyFullyDecodedRecordsInEachFamily() {
        val prefix = question + record(1, v4) + record(28, v6)
        val alias = byteArrayOf(3, 119, 119, 119) + pointer
        val third = record(1, v4.copyOf().apply { this[3] = 2 }, alias)
        val fourth = record(28, v6.copyOf().apply { this[15] = 2 }, alias)
        val tail = third + fourth
        for (length in 0..tail.size) {
            val packet = prefix + tail.copyOf(length)
            val addresses4 = listOf("192.0.2.1", "192.0.2.2").take(if (length < third.size) 1 else 2)
            val addresses6 = listOf("2001:db8:0:0:0:0:0:1", "2001:db8:0:0:0:0:0:2")
                .take(if (length < tail.size) 1 else 2)
            assertEquals(addresses4, DnsMessage.parseAAnswers(packet), "A tail=$length")
            assertEquals(addresses6, DnsMessage.parseAAAAAnswers(packet), "AAAA tail=$length")
        }
    }

    @Test
    fun fullAnswerCountAndLengthFieldsAllowSkippingLargeRecords() {
        val large = pointer + byteArrayOf(0, 16, 0, 1, 0, 0, 0, 1, 1, 0) + ByteArray(256)
        val header = question.copyOf().apply {
            this[6] = 1
            this[7] = 0
        }
        val filler = record(16, byteArrayOf())
        val prefix = (1..253).fold(header + large) { bytes, _ -> bytes + filler }
        val message = prefix + record(1, v4) + record(28, v6)
        assertEquals(listOf("192.0.2.1"), DnsMessage.parseAAnswers(message))
        assertEquals(listOf("2001:db8:0:0:0:0:0:1"), DnsMessage.parseAAAAAnswers(message))
    }

    @Test
    fun fallbackIsPerQueryWhenPrimaryReturnsOnlyAnotherFamily() = runBlocking {
        val calls = mutableListOf<String>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            calls += request.url.encodedPath
            val payload = if (calls.size == 1) record(28, v6) else record(1, v4)
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body((question.copyOf().apply { this[7] = 1 } + payload).toResponseBody()).build()
        }.build()
        val resolvers = listOf("one", "two", "three").map {
            DohResolver(endpoint = "https://example.invalid/$it", client = client).asDnsResolver()
        }
        val chain = DnsResolverChain(resolvers)
        repeat(2) {
            assertEquals(DohResult.Ok(listOf("192.0.2.1")), chain.resolve("example.org"))
        }
        assertEquals(listOf("/one", "/two", "/one"), calls)
    }
}
