package ru.ozero.desktop.engines.tgwss

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TelegramInitSocksValidationMatrixTest {
    @Test
    fun `init rewriting preserves source and writes each supported data center form`() {
        val sourceHeaders = mutableListOf<ByteArray>()
        supportedInitHeaderCases().forEach { (marker, dc, media) ->
            val expectedDc = if (media) -dc else dc
            val source = initHeader(marker, currentDc = expectedDc)
            sourceHeaders += source.copyOf()

            val result = TelegramInit.prepare(source, TelegramDestination(dc, media))

            assertTrue(result != null, "marker=$marker dc=$dc media=$media")
            assertNotSame(source, result)
            assertArrayEquals(sourceHeaders.last(), source)
            assertEquals(expectedDc, readClearDc(checkNotNull(result)), "marker=$marker dc=$dc media=$media")
        }
    }

    @Test
    fun `init rejects oversized headers and every noncanonical marker or data center mismatch`() {
        val destination = TelegramDestination(3, false)
        listOf(TelegramInit.SIZE - 1, TelegramInit.SIZE + 1, TelegramInit.SIZE + 32).forEach { size ->
            assertNull(TelegramInit.prepare(ByteArray(size), destination), "header size=$size")
        }
        listOf(0, 0x44, 0xff).forEach { marker ->
            assertNull(TelegramInit.prepare(initHeader(marker), destination), "marker=$marker")
        }
        listOf(-3, -1, 1, 2, 4, 255).forEach { dc ->
            assertNull(TelegramInit.prepare(initHeader(0xef, currentDc = dc), destination), "dc=$dc")
        }
        assertNull(TelegramInit.prepare(initHeader(0xdd, corruptMarker = true), destination))
    }

    @Test
    fun `SOCKS negotiation stops at rejected methods without sending a destination reply`() {
        val output = ByteArrayOutputStream()
        assertNull(TelegramSocks.negotiate(input(byteArrayOf(5, 1, 2)), output))
        assertArrayEquals(byteArrayOf(5, -1), output.toByteArray())
    }

    @Test
    fun `SOCKS negotiation accepts no-auth among multiple offered methods`() {
        val bytes = byteArrayOf(5, 3, 2, 1, 0) + connectRequest(
            address = byteArrayOf(149.toByte(), 154.toByte(), 175.toByte(), 50),
            port = 443,
        )
        val output = ByteArrayOutputStream()

        assertEquals(TelegramDestination(1, false), TelegramSocks.negotiate(input(bytes), output))
        assertArrayEquals(byteArrayOf(5, 0, 5, 0, 0, 1, 0, 0, 0, 0, 0, 0), output.toByteArray())
    }

    @Test
    fun `SOCKS command matrix rejects unsupported operations before consuming addresses`() {
        listOf(false, true).forEach { fullTunnel ->
            listOf(0, 2, 4, 255).forEach { command ->
                val output = ByteArrayOutputStream()
                val request = byteArrayOf(5, 1, 0, 5, command.toByte(), 0, 1)

                assertNull(
                    TelegramSocks.readRequest(input(request), output, fullTunnel),
                    "cmd=$command full=$fullTunnel",
                )
                assertArrayEquals(byteArrayOf(5, 0) + reply(7), output.toByteArray())
            }
        }
    }

    @Test
    fun `SOCKS address type matrix accepts ipv4 domain and ipv6 only in full tunnel mode`() {
        val addressCases = listOf(
            1 to byteArrayOf(192.toByte(), 0, 2, 8),
            3 to ByteArray(255) { (it % 26 + 'a'.code).toByte() },
            4 to ByteArray(16) { (it * 11).toByte() },
        )
        addressCases.forEach { (type, address) ->
            listOf(0, 65_535).forEach { port ->
                val request = SocksRequest(1, address, port, type)
                val output = ByteArrayOutputStream()
                val parsed = TelegramSocks.readRequest(
                    input(byteArrayOf(5, 1, 0) + request.encode()),
                    output,
                    fullTunnel = true,
                )

                assertEquals(1, parsed?.command, "type=$type port=$port")
                assertEquals(type, parsed?.type, "type=$type port=$port")
                assertArrayEquals(address, parsed?.address, "type=$type port=$port")
                assertEquals(port, parsed?.port, "type=$type port=$port")
                assertArrayEquals(byteArrayOf(5, 0), output.toByteArray())
            }
        }
    }

    @Test
    fun `SOCKS address rejection distinguishes unsupported type from unavailable tunnel type`() {
        listOf(0, 2, 5, 255).forEach { type ->
            val output = ByteArrayOutputStream()
            assertNull(
                TelegramSocks.readRequest(
                    input(byteArrayOf(5, 1, 0, 5, 1, 0, type.toByte())),
                    output,
                    fullTunnel = true,
                ),
            )
            assertArrayEquals(byteArrayOf(5, 0) + reply(8), output.toByteArray(), "type=$type")
        }

        listOf(3, 4).forEach { type ->
            val output = ByteArrayOutputStream()
            assertNull(
                TelegramSocks.readRequest(
                    input(byteArrayOf(5, 1, 0, 5, 1, 0, type.toByte())),
                    output,
                    fullTunnel = false,
                ),
            )
            assertArrayEquals(byteArrayOf(5, 0) + reply(8), output.toByteArray(), "type=$type")
        }
    }

    @Test
    fun `SOCKS incomplete greeting and method lists fail without sending premature replies`() {
        val cases = listOf(
            byteArrayOf(),
            byteArrayOf(5),
            byteArrayOf(5, 2, 0),
        )
        cases.forEachIndexed { index, bytes ->
            val output = ByteArrayOutputStream()
            assertThrows(EOFException::class.java) {
                TelegramSocks.readRequest(input(bytes), output, fullTunnel = true)
            }
            assertEquals(0, output.size(), "case=$index")
        }
    }

    @Test
    fun `SOCKS malformed request version and reserved byte stop before address parsing`() {
        listOf(
            byteArrayOf(4, 1, 0, 1) to byteArrayOf(),
            byteArrayOf(5, 1, 0, 5, 1, 1, 1) to byteArrayOf(5, 0),
        ).forEach { (bytes, expectedReply) ->
            val output = ByteArrayOutputStream()
            assertNull(TelegramSocks.readRequest(input(bytes), output, fullTunnel = true))
            assertArrayEquals(expectedReply, output.toByteArray())
        }
    }

    private fun connectRequest(address: ByteArray, port: Int): ByteArray =
        SocksRequest(1, address, port, 1).encode()

    private fun supportedInitHeaderCases(): List<Triple<Int, Int, Boolean>> =
        listOf(0xef, 0xee, 0xdd).flatMap { marker ->
            listOf(1, 2, 5).flatMap { dc ->
                listOf(false, true).map { media -> Triple(marker, dc, media) }
            }
        }

    private fun reply(code: Int): ByteArray = byteArrayOf(5, code.toByte(), 0, 1, 0, 0, 0, 0, 0, 0)

    private fun input(bytes: ByteArray) = DataInputStream(ByteArrayInputStream(bytes))

    private fun initHeader(marker: Int, currentDc: Int = 0, corruptMarker: Boolean = false): ByteArray {
        val header = ByteArray(TelegramInit.SIZE) { (it * 7 + 3).toByte() }
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(header.copyOfRange(8, 40), "AES"),
            IvParameterSpec(header.copyOfRange(40, 56)),
        )
        val stream = cipher.doFinal(ByteArray(TelegramInit.SIZE))
        val plain = ByteArray(8) { marker.toByte() }
        plain[4] = currentDc.toByte()
        plain[5] = (currentDc shr 8).toByte()
        if (corruptMarker) plain[3] = 0
        for (index in plain.indices) {
            header[56 + index] = (plain[index].toInt() xor stream[56 + index].toInt()).toByte()
        }
        return header
    }

    private fun readClearDc(header: ByteArray): Int {
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(header.copyOfRange(8, 40), "AES"),
            IvParameterSpec(header.copyOfRange(40, 56)),
        )
        val stream = cipher.doFinal(ByteArray(TelegramInit.SIZE))
        val low = (header[60].toInt() xor stream[60].toInt()) and 0xff
        val high = (header[61].toInt() xor stream[61].toInt()) and 0xff
        return (low or (high shl 8)).toShort().toInt()
    }
}
