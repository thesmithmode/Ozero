package ru.ozero.engineurnetwork.auth

import android.app.Application
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class RealUrnetworkIdentityFallbackTest {
    @TempDir
    lateinit var root: File

    private fun identity(directory: File): RealUrnetworkDeviceIdentity {
        val app = mockk<Application> {
            every { filesDir } returns directory
        }
        return RealUrnetworkDeviceIdentity(app)
    }

    @Test
    fun `concurrent callers share one in-memory identity when AndroidKeyStore is unavailable`() = runTest {
        val identity = identity(root)
        val publicKeys = List(8) { async { identity.pubkeyBase58() } }.awaitAll()
        val publicKey = publicKeys.distinct().single()
        val original = assertNotNull(identity.exportSeedForBackup())
        val copy = original.copyOf()
        original.fill(0)
        assertEquals(32, copy.size)
        assertContentEquals(copy, identity.exportSeedForBackup())
        assertFalse(identity.importSeedFromBackup(ByteArray(33)))
        val message = "session".encodeToByteArray()
        val signature = identity.sign(message)
        val verifier = Ed25519Signer().apply {
            init(false, Ed25519PublicKeyParameters(Base58.decode(publicKey), 0))
            update(message, 0, message.size)
        }

        assertTrue(verifier.verifySignature(signature))
        assertEquals(publicKey, identity.pubkeyBase58())
        assertTrue(File(root, "urnetwork").listFiles().orEmpty().isEmpty())
    }

    @Test
    fun `empty truncated and malformed envelopes never become raw identity seeds`() = runTest {
        val envelopes = listOf(
            byteArrayOf(),
            ByteArray(32),
            ByteArray(61).apply { this[0] = 11 },
            ByteArray(61).apply { this[0] = 17 },
            ByteArray(61).apply { this[0] = 12 },
        )

        envelopes.forEachIndexed { index, bytes ->
            val directory = File(root, index.toString())
            val file = File(directory, "urnetwork/device-keypair.bin")
            assertTrue(file.parentFile!!.mkdirs())
            file.writeBytes(bytes)
            val identity = identity(directory)

            val seed = assertNotNull(identity.exportSeedForBackup())
            assertEquals(32, seed.size)
            assertFalse(seed.contentEquals(bytes))
            assertContentEquals(seed, identity.exportSeedForBackup())
            assertContentEquals(bytes, file.readBytes())
            assertFalse(File(file.parentFile, "device-keypair.bin.tmp").exists())
        }
    }
}
