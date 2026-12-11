package ru.ozero.commoncrypto

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.InputStream
import java.io.OutputStream
import java.security.Key
import java.security.KeyStoreSpi
import java.security.Provider
import java.security.SecureRandom
import java.security.Security
import java.security.cert.Certificate
import java.security.spec.AlgorithmParameterSpec
import java.util.Collections
import javax.crypto.KeyGeneratorSpi
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AndroidKeystoreProviderTest {
    @Test
    fun generatesRandomizedAesKeyOnceAndReopensExistingPayload() {
        val store = MemoryStore()
        val generator = Generator(store)
        val provider = object : Provider("AndroidKeyStore", "1.0", "In-memory Android keystore") {
            init {
                putService(TestService(this, "KeyStore", name, store))
                putService(TestService(this, "KeyGenerator", "AES", generator))
            }
        }
        check(Security.addProvider(provider) > 0)
        try {
            val plaintext = "stored value".encodeToByteArray()
            val payload = AndroidKeystoreAtRest.cipher().encrypt(plaintext)
            val reopened = AndroidKeystoreAtRest.cipher()

            assertContentEquals(plaintext, reopened.decrypt(payload))
            val spec = generator.requests.single()
            assertEquals("ozero_prefs_at_rest_v1", spec.keystoreAlias)
            assertEquals(KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT, spec.purposes)
            assertEquals(256, spec.keySize)
            assertEquals(listOf("GCM"), spec.blockModes.toList())
            assertEquals(listOf("NoPadding"), spec.encryptionPaddings.toList())
            assertTrue(spec.isRandomizedEncryptionRequired)
        } finally {
            Security.removeProvider(provider.name)
        }
    }

    private class Generator(private val store: MemoryStore) : KeyGeneratorSpi() {
        val requests = mutableListOf<KeyGenParameterSpec>()

        override fun engineInit(params: AlgorithmParameterSpec, random: SecureRandom) {
            requests += params as KeyGenParameterSpec
        }

        override fun engineGenerateKey(): SecretKey {
            val bytes = ByteArray(requests.last().keySize / 8)
            SecureRandom().nextBytes(bytes)
            return SecretKeySpec(bytes, "AES").also { store.keys[requests.last().keystoreAlias] = it }
        }

        override fun engineInit(random: SecureRandom) = error("Expected key generation parameters")
        override fun engineInit(keysize: Int, random: SecureRandom) = error("Expected key generation parameters")
    }

    private class MemoryStore : KeyStoreSpi() {
        val keys = mutableMapOf<String, SecretKey>()

        override fun engineLoad(stream: InputStream?, password: CharArray?) = Unit
        override fun engineContainsAlias(alias: String) = alias in keys
        override fun engineGetKey(alias: String, password: CharArray?) = keys[alias]
        override fun engineIsKeyEntry(alias: String) = alias in keys
        override fun engineSize() = keys.size
        override fun engineAliases() = Collections.enumeration(keys.keys)
        override fun engineGetCertificateChain(alias: String) = null
        override fun engineGetCertificate(alias: String) = null
        override fun engineGetCertificateAlias(cert: Certificate) = null
        override fun engineIsCertificateEntry(alias: String) = false
        override fun engineGetCreationDate(alias: String) = null
        override fun engineSetCertificateEntry(alias: String, cert: Certificate) = error("No certificates")
        override fun engineDeleteEntry(alias: String) = error("Unexpected deletion")
        override fun engineStore(stream: OutputStream, password: CharArray?) = error("No serialization")
        override fun engineSetKeyEntry(alias: String, key: ByteArray, chain: Array<Certificate>) =
            error("Expected key generator")

        override fun engineSetKeyEntry(alias: String, key: Key, password: CharArray?, chain: Array<Certificate>) =
            error("Expected key generator")
    }
}

internal class TestService(provider: Provider, type: String, algorithm: String, private val spi: Any) :
    Provider.Service(provider, type, algorithm, spi.javaClass.name, null, null) {
    override fun newInstance(constructorParameter: Any?) = spi
}
