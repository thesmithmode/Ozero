package ru.ozero.commoncrypto

import java.security.AlgorithmParameters
import java.security.Key
import java.security.Provider
import java.security.SecureRandom
import java.security.Security
import java.security.spec.AlgorithmParameterSpec
import javax.crypto.CipherSpi
import javax.crypto.spec.SecretKeySpec
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import org.junit.jupiter.api.Test

class AesGcmProviderTest {
    @Test
    fun rejectsMissingAndWrongSizedProviderNoncesBeforeEncrypting() {
        val spi = InvalidNonceCipher()
        val provider = object : Provider("InvalidNonce", "1.0", "Invalid nonce test") {
            init {
                putService(TestService(this, "Cipher", "AES/GCM/NoPadding", spi))
            }
        }
        check(Security.insertProviderAt(provider, 1) == 1)
        try {
            val cipher = AesGcmAtRestCipher(SecretKeySpec(ByteArray(32), "AES"))
            for (nonce in listOf(null, ByteArray(11), ByteArray(13))) {
                spi.nonce = nonce
                assertFailsWith<IllegalStateException> { cipher.encrypt(byteArrayOf(1)) }
            }
            assertEquals(3, spi.nonceReads)
        } finally {
            Security.removeProvider(provider.name)
        }
    }

    private class InvalidNonceCipher : CipherSpi() {
        var nonce: ByteArray? = null
        var nonceReads = 0

        override fun engineGetIV(): ByteArray? {
            nonceReads++
            return nonce
        }

        override fun engineInit(mode: Int, key: Key, random: SecureRandom) = Unit
        override fun engineInit(mode: Int, key: Key, params: AlgorithmParameterSpec?, random: SecureRandom) = Unit
        override fun engineInit(mode: Int, key: Key, params: AlgorithmParameters?, random: SecureRandom) = Unit
        override fun engineSetMode(mode: String) = Unit
        override fun engineSetPadding(padding: String) = Unit
        override fun engineGetBlockSize() = 16
        override fun engineGetOutputSize(inputLen: Int) = inputLen + 16
        override fun engineGetParameters() = null
        override fun engineUpdate(input: ByteArray, offset: Int, length: Int) = unexpectedEncryption()
        override fun engineUpdate(input: ByteArray, offset: Int, length: Int, output: ByteArray, start: Int) =
            unexpectedEncryption()

        override fun engineDoFinal(input: ByteArray, offset: Int, length: Int) = unexpectedEncryption()
        override fun engineDoFinal(input: ByteArray, offset: Int, length: Int, output: ByteArray, start: Int) =
            unexpectedEncryption()

        private fun unexpectedEncryption(): Nothing = throw AssertionError("Invalid nonce reached encryption")
    }
}
