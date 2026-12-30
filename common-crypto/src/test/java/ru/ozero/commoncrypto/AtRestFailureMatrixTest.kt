package ru.ozero.commoncrypto

import java.util.concurrent.CancellationException
import javax.crypto.spec.SecretKeySpec
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import org.bouncycastle.util.encoders.Base64
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify

class AtRestFailureMatrixTest {
    @BeforeEach
    fun clearCipherState() {
        setCipherField("installedCipher", null)
        setCipherField("cached", null)
    }

    @AfterEach
    fun restoreCipherState() {
        setCipherField("installedCipher", null)
        setCipherField("cached", null)
        runCatching { unmockkObject(AndroidKeystoreAtRest) }
    }

    @Test
    fun `failed migration leaves plaintext untouched`() {
        AtRestSecrets.installCipher(object : AtRestCipher {
            override fun encrypt(plaintext: ByteArray): ByteArray = error("keystore unavailable")
            override fun decrypt(payload: ByteArray): ByteArray = error("not used")
        })

        assertNull(PreferenceAtRest.trySeal("legacy-secret"))
        assertEquals("legacy-secret", PreferenceAtRest.open("legacy-secret"))
    }

    @Test
    fun `migration cancellation is not swallowed`() {
        val cancelled = CancellationException("migration cancelled")
        AtRestSecrets.installCipher(object : AtRestCipher {
            override fun encrypt(plaintext: ByteArray): ByteArray = throw cancelled
            override fun decrypt(payload: ByteArray): ByteArray = error("not used")
        })

        assertSame(cancelled, assertThrows<CancellationException> { PreferenceAtRest.trySeal("secret") })
    }

    @Test
    fun `corrupt base64 and payload shorter than nonce plus tag are rejected`() {
        assertThrows<IllegalArgumentException> { PreferenceAtRest.open("${AtRestSecrets.PREFIX}%%%") }

        AtRestSecrets.installCipher(AesGcmAtRestCipher(SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")))
        val truncated = AtRestSecrets.PREFIX + Base64.toBase64String(ByteArray(28))
        assertThrows<IllegalArgumentException> { PreferenceAtRest.open(truncated) }
    }

    @Test
    fun `keystore cipher initialization is cached and installed override wins`() {
        val generated = object : AtRestCipher {
            override fun encrypt(plaintext: ByteArray): ByteArray = plaintext
            override fun decrypt(payload: ByteArray): ByteArray = payload
        }
        val override = object : AtRestCipher {
            override fun encrypt(plaintext: ByteArray): ByteArray = plaintext
            override fun decrypt(payload: ByteArray): ByteArray = payload
        }

        mockkObject(AndroidKeystoreAtRest)
        every { AndroidKeystoreAtRest.cipher() } returns generated

        assertSame(generated, AtRestSecrets.cipher())
        assertSame(generated, AtRestSecrets.cipher())
        verify(exactly = 1) { AndroidKeystoreAtRest.cipher() }

        AtRestSecrets.installCipher(override)
        assertSame(override, AtRestSecrets.cipher())
    }

    @Test
    fun `cached cipher is reused without initializing keystore`() {
        val cached = object : AtRestCipher {
            override fun encrypt(plaintext: ByteArray): ByteArray = plaintext
            override fun decrypt(payload: ByteArray): ByteArray = payload
        }
        setCipherField("cached", cached)
        mockkObject(AndroidKeystoreAtRest)
        every { AndroidKeystoreAtRest.cipher() } throws AssertionError("cached value should be used")

        assertSame(cached, AtRestSecrets.cipher())
        verify(exactly = 0) { AndroidKeystoreAtRest.cipher() }
    }

    private fun setCipherField(name: String, value: AtRestCipher?) {
        AtRestSecrets::class.java.getDeclaredField(name).apply {
            isAccessible = true
            set(AtRestSecrets, value)
        }
    }
}
