package ru.ozero.commoncrypto

import javax.crypto.spec.SecretKeySpec
import kotlin.test.assertContentEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test

class AesGcmAtRestNonceTest {
    @Test
    fun `each encryption gets an independent nonce and both payloads decrypt`() {
        val cipher = AesGcmAtRestCipher(SecretKeySpec(ByteArray(32) { it.toByte() }, "AES"))
        val plaintext = "profile credentials".toByteArray(Charsets.UTF_8)

        val firstPayload = cipher.encrypt(plaintext)
        val secondPayload = cipher.encrypt(plaintext)

        assertTrue(firstPayload.size > NONCE_SIZE + TAG_SIZE)
        assertTrue(secondPayload.size > NONCE_SIZE + TAG_SIZE)
        assertFalse(
            firstPayload.copyOfRange(0, NONCE_SIZE).contentEquals(
                secondPayload.copyOfRange(0, NONCE_SIZE),
            ),
            "AES-GCM must never reuse the nonce for separately encrypted preference values",
        )
        assertContentEquals(plaintext, cipher.decrypt(firstPayload))
        assertContentEquals(plaintext, cipher.decrypt(secondPayload))
    }

    private companion object {
        const val NONCE_SIZE = 12
        const val TAG_SIZE = 16
    }
}
