package ru.ozero.desktop.engines.urnetwork

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class UrnetworkBase58Test {
    @Test
    fun `encodes empty and zero-prefixed values without losing leading zero bytes`() {
        assertEquals("", UrnetworkBase58.encode(byteArrayOf()))
        assertEquals("1", UrnetworkBase58.encode(byteArrayOf(0)))
        assertEquals("111", UrnetworkBase58.encode(byteArrayOf(0, 0, 0)))
        assertEquals("112", UrnetworkBase58.encode(byteArrayOf(0, 0, 1)))
        assertEquals("11JxF12TrwUP45BMd", UrnetworkBase58.encode(byteArrayOf(0, 0) + "Hello World".encodeToByteArray()))
    }

    @Test
    fun `encodes unsigned high-bit bytes as positive base58 values`() {
        assertEquals("3D", UrnetworkBase58.encode(byteArrayOf(0x80.toByte())))
        assertEquals("5Q", UrnetworkBase58.encode(byteArrayOf(0xff.toByte())))
        assertEquals("13D", UrnetworkBase58.encode(byteArrayOf(0, 0x80.toByte())))
        assertEquals("JxF12TrwUP45BMd", UrnetworkBase58.encode("Hello World".encodeToByteArray()))
    }

    @Test
    fun `encodes a published bitcoin address vector without mutating its input`() {
        val addressPayload = "00010966776006953D5567439E5E39F86A0D273BEED61967F6"
            .chunked(2)
            .map { it.toInt(16).toByte() }
            .toByteArray()
        val original = addressPayload.copyOf()

        assertEquals("16UwLL9Risc3QfPqBUvKofHmBQ7wMtjvM", UrnetworkBase58.encode(addressPayload))
        assertEquals(original.toList(), addressPayload.toList())
    }
}
