package ru.ozero.desktop.engines.masque

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class MasqueTrafficProofTest {
    @Test
    fun `HTTP response requires a complete successful status line`() {
        for (status in listOf("HTTP/1.1 200 OK\r\n", "HTTP/1.0 200 OK\r\n")) {
            val output = ByteArrayOutputStream()
            assertTrue(verifyMasqueHttpExchange(ByteArrayInputStream(status.toByteArray()), output))
            assertEquals(
                "GET /cdn-cgi/trace HTTP/1.1\r\nHost: 1.1.1.1\r\nConnection: close\r\n\r\n",
                output.toString(Charsets.US_ASCII),
            )
        }
        for (status in listOf("", "HTTP/1.1 200 OK", "HTTP/1.1 403 Forbidden\r\n", "x".repeat(129))) {
            assertFalse(verifyMasqueHttpExchange(ByteArrayInputStream(status.toByteArray()), ByteArrayOutputStream()))
        }
    }
}
