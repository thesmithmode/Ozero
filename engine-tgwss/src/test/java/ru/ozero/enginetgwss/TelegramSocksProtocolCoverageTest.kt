package ru.ozero.enginetgwss

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import kotlin.test.assertEquals

class TelegramSocksProtocolCoverageTest {
    @Test
    fun `unsupported protocol version receives no SOCKS method negotiation`() {
        val output = ByteArrayOutputStream()

        assertNull(TelegramSocks.readRequest(input(4, 1, 0), output, fullTunnel = true))

        assertEquals(0, output.size())
    }

    @Test
    fun `invalid request version and reserved byte stop before address parsing`() {
        for (request in listOf(
            byteArrayOf(4, 1, 0, 1, 127, 0, 0, 1, 0, 80),
            byteArrayOf(5, 1, 1, 1, 127, 0, 0, 1, 0, 80),
        )) {
            val output = ByteArrayOutputStream()
            assertNull(
                TelegramSocks.readRequest(
                    input(5, 1, 0, *request.map { it.toInt() and 0xff }.toIntArray()),
                    output,
                    fullTunnel = true,
                ),
            )
            assertArrayEquals(byteArrayOf(5, 0), output.toByteArray())
        }
    }

    @Test
    fun `full tunnel rejects unsupported commands and address types with protocol replies`() {
        val unsupportedCommandOutput = ByteArrayOutputStream()
        assertNull(
            TelegramSocks.readRequest(
                input(5, 1, 0, 5, 2, 0, 1, 127, 0, 0, 1, 0, 80),
                unsupportedCommandOutput,
                fullTunnel = true,
            ),
        )
        assertArrayEquals(byteArrayOf(5, 0, 5, 7, 0, 1, 0, 0, 0, 0, 0, 0), unsupportedCommandOutput.toByteArray())

        val unsupportedAddressOutput = ByteArrayOutputStream()
        assertNull(
            TelegramSocks.readRequest(
                input(5, 1, 0, 5, 1, 0, 9),
                unsupportedAddressOutput,
                fullTunnel = true,
            ),
        )
        assertArrayEquals(byteArrayOf(5, 0, 5, 8, 0, 1, 0, 0, 0, 0, 0, 0), unsupportedAddressOutput.toByteArray())
    }

    @Test
    fun `empty domain address is rejected but nonempty domain remains unresolved`() {
        val emptyDomainOutput = ByteArrayOutputStream()
        assertNull(
            TelegramSocks.readRequest(
                input(5, 1, 0, 5, 1, 0, 3, 0),
                emptyDomainOutput,
                fullTunnel = true,
            ),
        )
        assertEquals(12, emptyDomainOutput.size())
        assertEquals(8, emptyDomainOutput.toByteArray()[3].toInt())

        val name = "example.test".encodeToByteArray()
        val validDomain = byteArrayOf(5, 1, 0, 5, 1, 0, 3, name.size.toByte()) + name + byteArrayOf(0, 80)
        val parsed = TelegramSocks.readRequest(
            input(5, 1, 0, *validDomain.copyOfRange(3, validDomain.size).map { it.toInt() and 0xff }.toIntArray()),
            ByteArrayOutputStream(),
            fullTunnel = true,
        )
        assertArrayEquals(validDomain.copyOfRange(3, validDomain.size), requireNotNull(parsed).encode())
        assertNull(parsed.telegram)
    }

    private fun input(vararg values: Int) = DataInputStream(ByteArrayInputStream(values.map(Int::toByte).toByteArray()))
}
