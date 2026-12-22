package ru.ozero.app.settings

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.preferencesOf
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.settings.AutoStartGateway
import ru.ozero.enginescore.settings.GfVpnOptions
import ru.ozero.enginescore.settings.SettingsKeys
import ru.ozero.enginescore.settings.SettingsModel
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SettingsRepositoryTransactionTest {
    private val store = Store()
    private val notifications = mutableListOf<Boolean>()
    private val repository = SettingsRepositoryImpl(
        store,
        object : AutoStartGateway {
            override fun setAutoStart(enabled: Boolean) {
                assertEquals(enabled, store.data.value[SettingsKeys.AUTO_START])
                notifications += enabled
            }
        },
    )

    @Test
    fun `failed preference commit leaves boot gateway and last durable choice unchanged`() = runTest {
        repository.setAutoStart(true)
        store.rejectCommit = true
        assertFailsWith<IOException> { repository.setAutoStart(false) }
        assertTrue(repository.settings.first().autoStart)
        assertEquals(listOf(true), notifications)

        store.rejectCommit = false
        repository.setAutoStart(false)
        assertFalse(repository.settings.first().autoStart)
        assertEquals(listOf(true, false), notifications)
    }

    @Test
    fun `adaptive options recover malformed data and merge edits against the last committed settings`() = runTest {
        store.data.value = preferencesOf(SettingsKeys.GFVPN_OPTIONS to "broken", SettingsKeys.IPV6_ENABLED to true)
        val first = GfVpnOptions(transport = "H2", simultaneousConnections = 2)
        assertEquals(GfVpnOptions.DEFAULT, repository.settings.first().gfVpnOptions)
        repository.updateGfVpnOptions { current ->
            assertEquals(GfVpnOptions.DEFAULT, current)
            first
        }
        assertFailsWith<IllegalArgumentException> {
            repository.updateGfVpnOptions { it.copy(maxConcurrentAttempts = 11) }
        }
        assertEquals(first.encode(), store.data.value[SettingsKeys.GFVPN_OPTIONS])

        repository.updateGfVpnOptions { it.copy(autoUpdate = false, bypassLocalServices = true) }
        val model = repository.settings.first()
        assertEquals(first.copy(autoUpdate = false, bypassLocalServices = true), model.gfVpnOptions)
        assertTrue(model.ipv6Enabled)
    }

    @Test
    fun `opera consent and priority commit atomically and preserve manual selection`() = runTest {
        repository.setManualEngine(EngineId.OPERA)
        repository.setEngineAutoPriority(listOf(EngineId.FPTN, EngineId.WARP, EngineId.TGWSS))
        val before = store.data.value
        store.rejectCommit = true
        assertFailsWith<IOException> { repository.setOperaAutoEnabled(true) }
        assertEquals(before, store.data.value)
        assertFalse(EngineId.OPERA in repository.settings.first().engineAutoPriority)

        store.rejectCommit = false
        repository.setOperaAutoEnabled(true)
        repository.setOperaAutoEnabled(true)
        val enabled = repository.settings.first().engineAutoPriority
        assertEquals(listOf(EngineId.FPTN, EngineId.WARP), enabled.take(2))
        assertEquals(1, enabled.count { it == EngineId.OPERA })
        assertFalse(EngineId.TGWSS in enabled)
        repository.setOperaAutoEnabled(false)
        val disabled = repository.settings.first()
        assertEquals(enabled - EngineId.OPERA, disabled.engineAutoPriority)
        assertEquals(EngineId.OPERA, disabled.manualEngine)
    }

    @Test
    fun `empty and unusable persisted priorities fall back to consent aware defaults`() = runTest {
        for (raw in listOf("", "TGWSS,unknown", " , ")) {
            store.data.value = preferencesOf(
                SettingsKeys.ENGINE_AUTO_PRIORITY to raw,
                SettingsKeys.OPERA_AUTO_ENABLED to true,
            )
            val expected = SettingsModel.DEFAULT_ENGINE_AUTO_PRIORITY + EngineId.OPERA
            assertEquals(expected, repository.settings.first().engineAutoPriority)
            repository.setEngineAutoPriority(listOf(EngineId.TGWSS))
            assertNull(store.data.value[SettingsKeys.ENGINE_AUTO_PRIORITY])
            assertEquals(expected, repository.settings.first().engineAutoPriority)
        }
    }

    @Test
    fun `persisted and new priorities respect consent and retain eligible engines in order`() = runTest {
        store.data.value = preferencesOf(
            SettingsKeys.ENGINE_AUTO_PRIORITY to " OPERA, TGWSS, FPTN, FPTN, unknown ",
        )
        val withoutOpera = repository.settings.first().engineAutoPriority
        assertEquals(EngineId.FPTN, withoutOpera.first())
        assertEquals(1, withoutOpera.count { it == EngineId.FPTN })
        assertFalse(EngineId.OPERA in withoutOpera)
        assertFalse(EngineId.TGWSS in withoutOpera)
        assertEquals(
            EngineId.entries.filter { !it.isStub && !it.manualStandaloneOnly && it != EngineId.OPERA }.toSet(),
            withoutOpera.toSet(),
        )

        repository.setEngineAutoPriority(listOf(EngineId.OPERA, EngineId.TGWSS, EngineId.WARP, EngineId.WARP))
        assertEquals("WARP", store.data.value[SettingsKeys.ENGINE_AUTO_PRIORITY])
        repository.setOperaAutoEnabled(true)
        repository.setEngineAutoPriority(listOf(EngineId.OPERA, EngineId.WARP, EngineId.OPERA, EngineId.TGWSS))
        assertEquals("OPERA,WARP", store.data.value[SettingsKeys.ENGINE_AUTO_PRIORITY])
        val withOpera = repository.settings.first().engineAutoPriority
        assertEquals(listOf(EngineId.OPERA, EngineId.WARP), withOpera.take(2))
        assertEquals(1, withOpera.count { it == EngineId.OPERA })
        assertFalse(EngineId.TGWSS in withOpera)
    }

    @Test
    fun `reselecting region retains pinned endpoint while explicit clearing removes only the pin`() = runTest {
        val endpoint = "edge.example,192.0.2.10:443"
        repository.setOperaSelection("random")
        repository.setOperaRegion("AM")
        repository.setOperaServerAddress(endpoint)
        repository.setOperaRegion("AM")
        assertEquals(endpoint, repository.settings.first().operaServerAddress)

        repository.setOperaServerAddress(null)
        val model = repository.settings.first()
        assertNull(store.data.value[SettingsKeys.OPERA_SERVER_ADDRESS])
        assertEquals("random", model.operaSelection)
        assertEquals("AM", model.operaRegion)
    }

    private class Store : DataStore<Preferences> {
        override val data = MutableStateFlow(preferencesOf())
        var rejectCommit = false

        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            val next = transform(data.value)
            if (rejectCommit) throw IOException("write failed")
            data.value = next
            return next
        }
    }
}
