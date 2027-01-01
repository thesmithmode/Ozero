package ru.ozero.app.di

import android.app.Application
import androidx.datastore.preferences.core.edit
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import ru.ozero.app.ui.settings.engines.singbox.SingboxProbeService
import ru.ozero.singboxroom.entity.SubscriptionGroup
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class SingboxProtectedStorageFailureMatrixTest : SingboxBackupStoreTestFixture() {
    @Test
    fun failedBatchEncryptionLeavesExistingProfilesUntouched() = runBlocking {
        val db = database()
        val group = db.subscriptionGroupDao().insert(SubscriptionGroup(name = "Fixture"))
        val raw = db.proxyProfileDao()
        val existing = raw.insert(row(group, "Existing"))
        val cipher = object : ProfileBlobCipher {
            var calls = 0
            override fun encrypt(bytes: ByteArray): ByteArray {
                if (++calls == 2) throw IOException("encryption failed")
                return bytes.reversedArray()
            }
            override fun decrypt(bytes: ByteArray) = bytes.reversedArray()
        }
        val protected = ProtectedProxyProfileDao(raw, cipher)
        val failure = runCatching { protected.insertAll(listOf(row(group, "First"), row(group, "Second"))) }
            .exceptionOrNull()
        assertTrue(failure is IOException)
        assertEquals(listOf(existing), raw.getByGroupId(group).map { it.id })
        assertEquals("Existing", raw.getById(existing)?.name)
    }

    @Test
    fun failedPreferenceEncryptionPreservesPreviousSelection() = runBlocking {
        val backing = Prefs()
        val original = byteArrayOf(1, 2, 3)
        backing.edit { it[SingboxProbeService.BEAN_KEY] = original }
        val cipher = object : ProfileBlobCipher {
            override fun encrypt(bytes: ByteArray): ByteArray = throw IOException("encryption failed")
            override fun decrypt(bytes: ByteArray) = bytes
        }
        val protected = ProtectedSingboxPreferences(backing, cipher)
        val failure = runCatching {
            protected.edit { it[SingboxProbeService.BEAN_KEY] = byteArrayOf(4, 5) }
        }.exceptionOrNull()
        assertTrue(failure is IOException)
        assertArrayEquals(original, backing.data.first()[SingboxProbeService.BEAN_KEY])
        assertArrayEquals(original, protected.data.first()[SingboxProbeService.BEAN_KEY])
    }

    @Test
    fun invalidDecryptedEnvelopeIsRejectedWithoutReplacingStoredBytes() = runBlocking {
        val db = database()
        val group = db.subscriptionGroupDao().insert(SubscriptionGroup(name = "Fixture"))
        val raw = db.proxyProfileDao()
        val cipher = object : ProfileBlobCipher {
            override fun encrypt(bytes: ByteArray) = bytes
            override fun decrypt(bytes: ByteArray) = byteArrayOf(2)
        }
        val protected = ProtectedProxyProfileDao(raw, cipher)
        val id = protected.insert(row(group, "Fixture"))
        val stored = requireNotNull(raw.getById(id)).beanBlob
        val failure = runCatching { protected.getById(id) }.exceptionOrNull()
        assertTrue(failure is IllegalArgumentException)
        assertEquals("Invalid protected profile", failure?.message)
        assertArrayEquals(stored, requireNotNull(raw.getById(id)).beanBlob)
    }
}
