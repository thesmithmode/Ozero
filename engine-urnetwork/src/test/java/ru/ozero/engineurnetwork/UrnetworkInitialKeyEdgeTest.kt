package ru.ozero.engineurnetwork

import android.app.Application
import android.security.keystore.KeyGenParameterSpec
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkStatic
import io.mockk.verify
import java.io.File
import java.security.KeyStore
import javax.crypto.KeyGenerator
import kotlin.test.assertContentEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.engineurnetwork.auth.RealUrnetworkDeviceIdentity

class UrnetworkInitialKeyEdgeTest {
    @TempDir
    lateinit var root: File

    @Test
    fun `first use provisions an AES key once and a fresh identity decrypts the saved seed`() {
        val app = mockk<Application>()
        every { app.filesDir } returns root
        val keys = mockk<KeyStore>(relaxUnitFun = true)
        val generated = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val generator = mockk<KeyGenerator>(relaxUnitFun = true)
        every { generator.generateKey() } returns generated
        every { keys.getKey("ozero_urn_dev_v1", null) } returns null andThen generated
        mockkStatic(KeyStore::class, KeyGenerator::class) {
            every { KeyStore.getInstance("AndroidKeyStore") } returns keys
            every { KeyGenerator.getInstance("AES", "AndroidKeyStore") } returns generator
            mockkConstructor(KeyGenParameterSpec.Builder::class) {
                val builder = mockk<KeyGenParameterSpec.Builder>()
                val spec = mockk<KeyGenParameterSpec>()
                every { anyConstructed<KeyGenParameterSpec.Builder>().setBlockModes("GCM") } returns builder
                every { builder.setEncryptionPaddings("NoPadding") } returns builder
                every { builder.setKeySize(256) } returns builder
                every { builder.build() } returns spec
                runBlocking {
                    val seed = assertNotNull(RealUrnetworkDeviceIdentity(app).exportSeedForBackup())
                    val file = File(root, "urnetwork/device-keypair.bin")
                    assertTrue(file.isFile)
                    assertFalse(file.readBytes().contentEquals(seed))
                    assertContentEquals(seed, RealUrnetworkDeviceIdentity(app).exportSeedForBackup())
                }
                verify(exactly = 1) { generator.init(spec) }
                verify(exactly = 1) { generator.generateKey() }
            }
        }
    }
}
