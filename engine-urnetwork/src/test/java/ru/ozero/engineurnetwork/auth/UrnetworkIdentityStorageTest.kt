package ru.ozero.engineurnetwork.auth

import android.app.Application
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class UrnetworkIdentityStorageTest {
    @TempDir
    lateinit var root: File

    private fun withStoredKey(block: suspend (Application, SecretKey, File) -> Unit) {
        val app = mockk<Application>()
        every { app.filesDir } returns root
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val keys = mockk<KeyStore>(relaxUnitFun = true)
        every { keys.getKey("ozero_urn_dev_v1", null) } returns key
        mockkStatic(KeyStore::class) {
            every { KeyStore.getInstance("AndroidKeyStore") } returns keys
            runBlocking { block(app, key, File(root, "urnetwork/device-keypair.bin")) }
        }
    }

    @Test
    fun `import replaces encrypted identity and a new instance reloads a private copy`() = withStoredKey { app, _, file ->
        val identity = RealUrnetworkDeviceIdentity(app)
        val seed = ByteArray(32) { it.toByte() }
        val original = seed.copyOf()
        assertTrue(identity.importSeedFromBackup(seed))
        seed.fill(0)
        assertContentEquals(original, identity.exportSeedForBackup())
        assertFalse(file.readBytes().contentEquals(original))
        assertContentEquals(original, RealUrnetworkDeviceIdentity(app).exportSeedForBackup())
        assertTrue(identity.importSeedFromBackup(seed))
        assertContentEquals(seed, RealUrnetworkDeviceIdentity(app).exportSeedForBackup())
        assertFalse(File(file.parentFile, "device-keypair.bin.tmp").exists())
    }

    @Test
    fun `valid GCM envelope containing a seed of incorrect length is replaced`() = withStoredKey { app, key, file ->
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key) }
        val ciphertext = cipher.doFinal(ByteArray(33))
        check(file.parentFile!!.mkdirs())
        file.writeBytes(byteArrayOf(cipher.iv.size.toByte()) + cipher.iv + ciphertext)
        val restored = assertNotNull(RealUrnetworkDeviceIdentity(app).exportSeedForBackup())
        assertTrue(restored.size == 32)
        assertContentEquals(restored, RealUrnetworkDeviceIdentity(app).exportSeedForBackup())
    }

    @Test
    fun `rename conflict preserves current identity and removes temporary file`() = withStoredKey { app, _, file ->
        val identity = RealUrnetworkDeviceIdentity(app)
        val seed = assertNotNull(identity.exportSeedForBackup())
        check(file.delete())
        check(file.mkdir())
        assertFailsWith<IllegalStateException> { identity.importSeedFromBackup(ByteArray(32)) }
        assertContentEquals(seed, identity.exportSeedForBackup())
        assertTrue(file.isDirectory)
        assertFalse(File(file.parentFile, "device-keypair.bin.tmp").exists())
    }
}
