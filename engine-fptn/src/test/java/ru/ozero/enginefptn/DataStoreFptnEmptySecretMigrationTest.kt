package ru.ozero.enginefptn

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.commoncrypto.PreferenceAtRest
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DataStoreFptnEmptySecretMigrationTest {
    @TempDir
    lateinit var directory: File

    @Test
    fun `empty encrypted preference is treated as no token without rewriting it`() = runTest {
        val sealedKey = stringPreferencesKey("fptn_token_enc")
        val dataStore = PreferenceDataStoreFactory.create(
            scope = backgroundScope,
            produceFile = { File(directory, "empty-secret.preferences_pb") },
        )
        dataStore.edit { it[sealedKey] = "" }
        assertEquals("", DataStoreFptnConfigStore(dataStore).config().first().token)
        assertEquals("", dataStore.data.first()[sealedKey])
    }

    @Test
    fun `blank obsolete plaintext is removed without touching an existing encrypted token`() = runTest {
        installDefaultAtRestCipher()
        val plainKey = stringPreferencesKey("fptn_token")
        val sealedKey = stringPreferencesKey("fptn_token_enc")
        val sealed = PreferenceAtRest.seal("fixture-token")
        val dataStore = PreferenceDataStoreFactory.create(
            scope = backgroundScope,
            produceFile = { File(directory, "blank-secret.preferences_pb") },
        )
        dataStore.edit {
            it[plainKey] = "  "
            it[sealedKey] = sealed
        }
        assertEquals("fixture-token", DataStoreFptnConfigStore(dataStore).config().first().token)
        val result = dataStore.data.first()
        assertNull(result[plainKey])
        assertEquals(sealed, result[sealedKey])
    }
}
