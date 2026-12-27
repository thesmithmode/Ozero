package ru.ozero.app.di

import android.app.Application
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.room.Room
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import ru.ozero.app.ui.settings.engines.singbox.SingboxProbeService
import ru.ozero.corebackup.BackupSingbox
import ru.ozero.enginesingbox.SINGBOX_AUTO_GROUP_KEY
import ru.ozero.enginesingbox.SINGBOX_PINNED_PROFILE_KEY
import ru.ozero.enginesingbox.SINGBOX_PIN_IDENTITY_KEY
import ru.ozero.enginesingbox.singboxExcludedCountriesKey
import ru.ozero.singboxfmt.KryoSerializer
import ru.ozero.singboxfmt.ShadowsocksBean
import ru.ozero.singboxfmt.TrojanBean
import ru.ozero.singboxroom.SingboxDatabase
import ru.ozero.singboxroom.entity.ProxyProfile
import ru.ozero.singboxroom.entity.SubscriptionGroup
import java.io.IOException
import java.util.UUID

abstract class SingboxBackupStoreTestFixture {

    private val databases = mutableListOf<SingboxDatabase>()
    protected val context: Application get() = RuntimeEnvironment.getApplication()

    protected fun database(): SingboxDatabase = Room.inMemoryDatabaseBuilder(
        RuntimeEnvironment.getApplication(), SingboxDatabase::class.java,
    ).allowMainThreadQueries().build().also { databases.add(it) }

    @After
    fun close() {
        databases.forEach { it.close() }
    }

    protected class Prefs : DataStore<Preferences> {
        private val current = MutableStateFlow(emptyPreferences())
        override val data: Flow<Preferences> = current
        var failWrites = false
        var failWritesAfterNextSave = false
        var failOnceAfterSaving: ((Preferences) -> Preferences)? = null
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
            if (failWrites) throw IOException("fixture: disk full")
            val next = transform(current.value)
            current.value = next
            if (failWritesAfterNextSave) {
                failWritesAfterNextSave = false
                failWrites = true
            }
            val lateFailure = failOnceAfterSaving
            if (lateFailure != null) {
                failOnceAfterSaving = null
                current.value = lateFailure(next)
                throw IOException("fixture: save completed before the failure was observed")
            }
            return next
        }
    }

    protected fun row(group: Long, name: String) = ProxyProfile(
        groupId = group, name = name, protocolType = 2, latencyMs = 42,
        beanBlob = KryoSerializer.serialize(
            TrojanBean().apply {
                serverAddress = "fixture.invalid"
                serverPort = 443
                password = "synthetic-fixture"
                this.name = name
            },
        ),
    )

}
