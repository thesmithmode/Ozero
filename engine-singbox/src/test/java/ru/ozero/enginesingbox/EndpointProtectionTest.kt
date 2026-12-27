package ru.ozero.enginesingbox

import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import kotlin.test.assertEquals

class EndpointProtectionTest {
    @Test
    fun `the child receives no acknowledgement for malformed requests or a failed protect`() {
        val response = ByteArrayOutputStream()
        val calls = mutableListOf<Int>()
        val protect: (Int) -> Boolean = {
            calls += it
            it == 9
        }
        acknowledgeProtectedSocket(0, listOf(9), response, protect)
        acknowledgeProtectedSocket(1, emptyList(), response, protect)
        acknowledgeProtectedSocket(1, listOf(9, 10), response, protect)
        acknowledgeProtectedSocket(1, listOf(8), response, protect)
        assertEquals(0, response.size())
        assertEquals(listOf(8), calls)
        acknowledgeProtectedSocket(1, listOf(9), response, protect)
        assertEquals(1, response.size())
        assertEquals(listOf(8, 9), calls)
    }
}
