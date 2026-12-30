package ru.ozero.commoncrypto

import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.test.assertSame
import javax.crypto.spec.SecretKeySpec
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class AndroidKeystoreAtRestTest {
    @BeforeEach
    fun clearCipherState() {
        setCipherField("installedCipher", null)
        setCipherField("cached", null)
    }

    @AfterEach
    fun restoreCipherState() {
        setCipherField("installedCipher", null)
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

    @Test
    fun waitingCallerPicksUpAnInstalledOverrideBeforeTheCachedCipher() {
        val installed = newCipher()

        val observed = cipherAfterLockContention {
            setCipherField("cached", newCipher())
            AtRestSecrets.installCipher(installed)
        }

        assertSame(installed, observed)
    }

    @Test
    fun waitingCallerReusesTheCipherCachedByTheLockOwner() {
        val cached = newCipher()

        val observed = cipherAfterLockContention { setCipherField("cached", cached) }

        assertSame(cached, observed)
    }

    @Test
    fun migrationReturnsCiphertextWhenEncryptionSucceeds() {
        AtRestSecrets.installCipher(newCipher())

        val stored = checkNotNull(PreferenceAtRest.trySeal("legacy"))

        assertTrue(PreferenceAtRest.isSealed(stored))
        assertEquals("legacy", PreferenceAtRest.open(stored))
    }

    private fun newCipher() = AesGcmAtRestCipher(SecretKeySpec(ByteArray(32), "AES"))

    private fun cipherAfterLockContention(publish: () -> Unit): AtRestCipher {
        val lookup = FutureTask { AtRestSecrets.cipher() }
        val caller = Thread(lookup)
        synchronized(AtRestSecrets) {
            caller.start()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (caller.state != Thread.State.BLOCKED && System.nanoTime() < deadline) Thread.yield()
            assertEquals(Thread.State.BLOCKED, caller.state)
            publish()
        }
        return lookup.get(5, TimeUnit.SECONDS)
    }

    private fun setCipherField(name: String, value: AtRestCipher?) {
        AtRestSecrets::class.java.getDeclaredField(name).apply {
            isAccessible = true
            set(AtRestSecrets, value)
        }
    }
}
