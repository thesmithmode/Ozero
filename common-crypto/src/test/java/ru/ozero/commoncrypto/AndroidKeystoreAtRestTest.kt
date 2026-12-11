package ru.ozero.commoncrypto

import kotlin.test.assertContentEquals
import java.security.KeyStore
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class AndroidKeystoreAtRestTest {
    @Test
    fun `creates an AES GCM keystore key then reuses it to open the ciphertext`() {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (keyStore.containsAlias("ozero_prefs_at_rest_v1")) {
            keyStore.deleteEntry("ozero_prefs_at_rest_v1")
        }

        val firstCipher = AndroidKeystoreAtRest.cipher()
        val sealed = firstCipher.encrypt("persisted-secret".toByteArray())

        val reopenedCipher = AndroidKeystoreAtRest.cipher()

        assertContentEquals("persisted-secret".toByteArray(), reopenedCipher.decrypt(sealed))
    }
}
