package ru.ozero.commondns

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okio.Buffer
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class DohQueryBoundaryTest {
    @Test
    fun `wire names at 255 bytes reach transport while one extra byte is rejected for both families`() = runBlocking {
        val maximum = List(3) { "a".repeat(63) }.joinToString(".") + "." + "b".repeat(61)
        val queries = mutableListOf<ByteArray>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val buffer = Buffer()
            checkNotNull(chain.request().body).writeTo(buffer)
            queries += buffer.readByteArray()
            throw IOException("offline")
        }.build()
        val resolver = DohResolver(client = client)
        val invalid = DohResult.Failure("invalid hostname")
        assertEquals(invalid, resolver.resolve(maximum + "b"))
        assertEquals(invalid, resolver.resolveAAAA(maximum + "b"))
        assertEquals(0, queries.size)
        assertEquals(DohResult.Failure("offline"), resolver.resolve(".$maximum."))
        assertEquals(DohResult.Failure("offline"), resolver.resolveAAAA(maximum))
        assertEquals(2, queries.size)
        for ((query, type) in queries.zip(listOf(1, 28))) {
            assertEquals(12 + 255 + 4, query.size)
            assertEquals(listOf(63, 63, 63, 61), listOf(12, 76, 140, 204).map { query[it].toInt() })
            assertEquals(listOf(0, 0, type, 0, 1), query.takeLast(5).map(Byte::toInt))
        }
    }

    @Test
    fun `transport cancellation propagates without becoming a DNS failure or blocking the next query`() = runBlocking {
        val cancellation = CancellationException("lookup cancelled")
        var requests = 0
        val client = OkHttpClient.Builder().addInterceptor {
            if (++requests == 1) throw cancellation
            throw IOException("offline")
        }.build()
        val resolver = DohResolver(client = client)
        val thrown = assertFailsWith<CancellationException> { resolver.resolveAAAA("example.org") }
        assertEquals(cancellation.message, thrown.message)
        assertTrue(generateSequence<Throwable>(thrown) { it.cause }.any { it === cancellation })
        assertEquals(1, requests)
        assertEquals(DohResult.Failure("offline"), resolver.resolve("example.org"))
        assertEquals(2, requests)
    }
}
