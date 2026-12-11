package ru.ozero.commoncrypto

import javax.crypto.spec.SecretKeySpec
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class AndroidKeystoreAtRestTest {
    @BeforeEach
    fun clearCipherState() {
        setCipherField("override", null)
        setCipherField("cached", null)
    }

    @AfterEach
    fun restoreCipherState() {
        setCipherField("override", null)
        setCipherField("cached", null)
    }

    @Test
    fun `installed portable cipher seals preferences and opens them without platform keystore`() {
        AtRestSecrets.installCipher(
            AesGcmAtRestCipher(SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")),
        )

        val plaintext = "persisted-secret"
        val sealed = PreferenceAtRest.seal(plaintext)

        assertTrue(PreferenceAtRest.isSealed(sealed))
        assertEquals(plaintext, PreferenceAtRest.open(sealed))
        assertEquals(sealed, PreferenceAtRest.seal(sealed), "sealed values are idempotent")
    }

    private fun setCipherField(name: String, value: AtRestCipher?) {
        AtRestSecrets::class.java.getDeclaredField(name).apply {
            isAccessible = true
            set(AtRestSecrets, value)
        }
    }
}
