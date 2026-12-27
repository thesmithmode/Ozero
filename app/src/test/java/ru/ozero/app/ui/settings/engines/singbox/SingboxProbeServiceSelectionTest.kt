package ru.ozero.app.ui.settings.engines.singbox

import android.os.ParcelFileDescriptor
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.byteArrayPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.stringSetPreferencesKey
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginesingbox.RoutedProbeResult
import ru.ozero.enginesingbox.SingboxEngine
import ru.ozero.enginesingbox.SINGBOX_PINNED_PROFILE_KEY
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.VpnSocketProtector
import ru.ozero.enginescore.VpnSocketProtectorHolder
import ru.ozero.enginescore.settings.AppMode
import ru.ozero.enginescore.settings.ByeDpiUiSettings
import ru.ozero.enginescore.settings.HostsMode
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.SettingsRepository
import ru.ozero.enginescore.settings.SplitTunnelMode
import ru.ozero.enginescore.settings.TrafficMode
import ru.ozero.singboxconfig.PersistedProtocol
import ru.ozero.singboxfmt.EnterpriseVpnBean
import ru.ozero.singboxfmt.AbstractBean
import ru.ozero.singboxfmt.KryoSerializer
import ru.ozero.singboxfmt.VLESSBean
import ru.ozero.singboxroom.dao.ProxyProfileDao
import ru.ozero.singboxroom.entity.ProxyProfile
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SingboxProbeServiceSelectionTest : SingboxProbeServiceTestFixture() {

    @Test
    fun `probe result never replaces a missing pinned server`() = runTest {
        val prefsFlow = MutableStateFlow<Preferences>(
            mutablePreferencesOf(selectedProfileKey to 42L, SINGBOX_PINNED_PROFILE_KEY to 42L),
        )
        val dao = FakeProxyProfileDao()
        val candidate = makeProfile(7L, "probe.example", 443)
        val probe = FakeProfileProbe(mapOf("probe.example:443" to 24))
        SingboxProbeService(dao, flowDataStore(prefsFlow), probe).probeAndAutoSelect(listOf(candidate))
        assertEquals(24, dao.latencies[7L])
        assertEquals(42L, prefsFlow.value[selectedProfileKey])
        assertNull(prefsFlow.value[beanKey])
    }

    @Test
    fun `probeAndAutoSelect preserves auto-select mode while updating latency`() = runTest {
        val prefsFlow = MutableStateFlow<Preferences>(
            mutablePreferencesOf(selectedProfileKey to SingboxEngine.SELECTED_AUTO),
        )
        val dataStore = flowDataStore(prefsFlow)
        val dao = FakeProxyProfileDao()

        val profile = makeProfile(id = 7L, host = "probe.example", port = 443)
        val probe = FakeProfileProbe(mapOf("probe.example:443" to 24))

        SingboxProbeService(dao, dataStore, probe).probeAndAutoSelect(listOf(profile))

        assertEquals(SingboxEngine.SELECTED_AUTO, prefsFlow.value[selectedProfileKey])
        assertNull(prefsFlow.value[beanKey])
        assertEquals(24, dao.latencies[7L])
    }

    @Test
    fun `probeAndAutoSelect skips unsupported transport before selecting fastest profile`() = runTest {
        val prefsFlow = MutableStateFlow<Preferences>(mutablePreferencesOf())
        val dataStore = flowDataStore(prefsFlow)
        val dao = FakeProxyProfileDao()

        val unsupported = makeProfile(id = 8L, host = "unsupported.example", port = 443, type = "splithttp")
        val supported = makeProfile(id = 7L, host = "supported.example", port = 443)
        val probe = FakeProfileProbe(mapOf("supported.example:443" to 9))

        SingboxProbeService(dao, dataStore, probe).probeAndAutoSelect(listOf(unsupported, supported))

        assertEquals(SingboxProbeService.LATENCY_FAILED, dao.latencies[8L])
        assertEquals(7L, prefsFlow.value[selectedProfileKey])
    }

    @Test
    fun `probeAndAutoSelect marks corrupted bean as failed and never calls probe`() = runTest {
        val prefsFlow = MutableStateFlow<Preferences>(mutablePreferencesOf())
        val dataStore = flowDataStore(prefsFlow)
        val dao = FakeProxyProfileDao()
        val corrupted = ProxyProfile(
            id = 17L,
            groupId = 1L,
            name = "corrupted",
            beanBlob = byteArrayOf(1, 2, 3),
            protocolType = SingboxEngine.PROTOCOL_VLESS,
        )
        knownProfiles[corrupted.id] = corrupted
        val probe = CountingProfileProbe()
        val events = mutableListOf<Pair<Long, Boolean>>()
        val completed = mutableListOf<Long>()

        SingboxProbeService(dao, dataStore, probe).probeAndAutoSelect(
            profiles = listOf(corrupted),
            onProfileTestingChanged = { id, testing ->
                events += id to testing
            },
            onProfileCompleted = { completed += it },
        )

        assertEquals(SingboxProbeService.LATENCY_FAILED, dao.latencies[17L])
        assertEquals(0, probe.calls.get())
        assertTrue(events.isEmpty())
        assertEquals(listOf(17L), completed)
        assertNull(prefsFlow.value[selectedProfileKey])
    }

    @Test
    fun `probeAndAutoSelect rejects tcp-only fake when routed probe fails`() = runTest {
        val prefsFlow = MutableStateFlow<Preferences>(mutablePreferencesOf())
        val dataStore = flowDataStore(prefsFlow)
        val dao = FakeProxyProfileDao()
        val probe = CountingProfileProbe()

        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            val tcpOnly = makeProfile(id = 7L, host = "127.0.0.1", port = server.localPort)

            SingboxProbeService(dao, dataStore, probe)
                .probeAndAutoSelect(listOf(tcpOnly))
        }

        assertEquals(SingboxProbeService.LATENCY_FAILED, dao.latencies[7L])
        assertEquals(0, probe.calls.get())
        assertNull(prefsFlow.value[selectedProfileKey])
    }

    @Test
    fun `probeAndAutoSelect marks runtime busy as failed`() = runTest {
        val prefsFlow = MutableStateFlow<Preferences>(mutablePreferencesOf())
        val dataStore = flowDataStore(prefsFlow)
        val dao = FakeProxyProfileDao()
        val profile = makeProfile(id = 7L, host = "busy.example", port = 443)
        dao.latencies[7L] = 31

        SingboxProbeService(
            dao,
            dataStore,
            FakeProfileProbe(mapOf("busy.example:443" to LATENCY_SKIPPED_ACTIVE_RUNTIME)),
        )
            .probeAndAutoSelect(listOf(profile))

        assertEquals(SingboxProbeService.LATENCY_FAILED, dao.latencies[7L])
        assertEquals(SingboxProbeService.PROBE_ERROR_RUNTIME_BUSY, dao.errors[7L])
        assertNull(prefsFlow.value[selectedProfileKey])
    }

    @Test
    fun `probeAndAutoSelect records busy result without stopping active runtime`() = runTest {
        val prefsFlow = MutableStateFlow<Preferences>(mutablePreferencesOf())
        val dataStore = flowDataStore(prefsFlow)
        val dao = FakeProxyProfileDao()
        val profiles = listOf(
            makeProfile(id = 1L, host = "active-first.example", port = 443),
            makeProfile(id = 2L, host = "active-second.example", port = 443),
        )
        val probe = ActiveRuntimeBatchProfileProbe()

        SingboxProbeService(dao, dataStore, probe).probeAndAutoSelect(profiles)

        assertEquals(1, probe.batchCalls.get())
        assertEquals(0, probe.startCount.get())
        assertEquals(0, probe.stopCount.get())
        assertEquals(profiles.associate { it.id to SingboxProbeService.LATENCY_FAILED }, dao.latencies)
        assertEquals(profiles.associate { it.id to SingboxProbeService.PROBE_ERROR_RUNTIME_BUSY }, dao.errors)
        assertNull(prefsFlow.value[selectedProfileKey])
    }

    @Test
    fun `probeAndAutoSelect marks invalid port as failed and never calls probe`() = runTest {
        val prefsFlow = MutableStateFlow<Preferences>(mutablePreferencesOf())
        val dataStore = flowDataStore(prefsFlow)
        val dao = FakeProxyProfileDao()
        val invalidPort = makeProfile(id = 9L, host = "bad-port.example", port = 4_449_499)
        val probe = CountingProfileProbe()

        SingboxProbeService(dao, dataStore, probe).probeAndAutoSelect(listOf(invalidPort))

        assertEquals(SingboxProbeService.LATENCY_FAILED, dao.latencies[9L])
        assertEquals(0, probe.calls.get())
        assertNull(prefsFlow.value[selectedProfileKey])
    }

    @Test
    fun `probeAndAutoSelect breaks equal latency ties by input order not completion order`() = runTest {
        val prefsFlow = MutableStateFlow<Preferences>(mutablePreferencesOf())
        val dataStore = flowDataStore(prefsFlow)
        val dao = FakeProxyProfileDao()
        val first = makeProfile(id = 1L, host = "first.example", port = 443)
        val second = makeProfile(id = 2L, host = "second.example", port = 443)

        val probe = object : SingboxProfileProbe {
            override suspend fun probeLatencyMs(bean: AbstractBean, settings: SingboxProfileProbeSettings): Int {
                when (bean.serverAddress) {
                    "first.example" -> delay(50)
                    "second.example" -> delay(0)
                }
                return 42
            }
        }

        SingboxProbeService(dao, dataStore, probe).probeAndAutoSelect(listOf(first, second))

        assertEquals(1L, prefsFlow.value[selectedProfileKey])
        assertEquals(42, dao.latencies[1L])
        assertEquals(42, dao.latencies[2L])
    }

    @Test
    fun `probe result is ignored when profile payload changes during the probe`() = runTest {
        val prefsFlow = MutableStateFlow<Preferences>(mutablePreferencesOf())
        val dataStore = flowDataStore(prefsFlow)
        val dao = FakeProxyProfileDao()
        val profile = makeProfile(id = 17L, host = "replace-during-probe.example", port = 443)
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val probe = object : SingboxProfileProbe {
            override suspend fun probeLatencyMs(bean: AbstractBean, settings: SingboxProfileProbeSettings): Int {
                started.complete(Unit)
                release.await()
                return 10
            }
        }

        val job = launch {
            SingboxProbeService(dao, dataStore, probe).probeAndAutoSelect(listOf(profile))
        }
        started.await()
        knownProfiles[profile.id] = profile.copy(beanBlob = byteArrayOf(1, 2, 3))
        release.complete(Unit)
        job.join()

        assertTrue(dao.latencies.isEmpty())
        assertNull(prefsFlow.value[selectedProfileKey])
    }

    @Test
    fun `probe auto selection does not overwrite a newer selection`() = runTest {
        val prefsFlow = MutableStateFlow<Preferences>(mutablePreferencesOf(selectedProfileKey to 1L))
        val dataStore = flowDataStore(prefsFlow)
        val dao = FakeProxyProfileDao()
        val profile = makeProfile(id = 2L, host = "probe.example", port = 443)
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val probe = object : SingboxProfileProbe {
            override suspend fun probeLatencyMs(bean: AbstractBean, settings: SingboxProfileProbeSettings): Int {
                started.complete(Unit)
                release.await()
                return 10
            }
        }

        val job = launch {
            SingboxProbeService(dao, dataStore, probe).probeAndAutoSelect(listOf(profile))
        }
        started.await()
        prefsFlow.value = mutablePreferencesOf(selectedProfileKey to 3L)
        release.complete(Unit)
        job.join()

        assertEquals(3L, prefsFlow.value[selectedProfileKey])
        assertNull(prefsFlow.value[beanKey])
        assertEquals(10, dao.latencies[2L])
    }

    @Test
    fun `probeAndAutoSelect with empty profiles leaves prefs and latencies unchanged`() = runTest {
        val prefsFlow = MutableStateFlow<Preferences>(mutablePreferencesOf())
        val dataStore = flowDataStore(prefsFlow)
        val dao = FakeProxyProfileDao()

        SingboxProbeService(dao, dataStore, FakeProfileProbe(emptyMap())).probeAndAutoSelect(emptyList())

        assertTrue(dao.latencies.isEmpty())
        assertNull(prefsFlow.value[selectedProfileKey])
        assertNull(prefsFlow.value[beanKey])
    }

    @Test
    fun `probeAndAutoSelect leaves selection unset when all probes fail`() = runTest {
        val prefsFlow = MutableStateFlow<Preferences>(mutablePreferencesOf())
        val dataStore = flowDataStore(prefsFlow)
        val dao = FakeProxyProfileDao()
        val first = makeProfile(id = 1L, host = "first.example", port = 443)
        val second = makeProfile(id = 2L, host = "second.example", port = 443)

        SingboxProbeService(dao, dataStore, FakeProfileProbe(emptyMap())).probeAndAutoSelect(listOf(first, second))

        assertEquals(SingboxProbeService.LATENCY_FAILED, dao.latencies[1L])
        assertEquals(SingboxProbeService.LATENCY_FAILED, dao.latencies[2L])
        assertNull(prefsFlow.value[selectedProfileKey])
        assertNull(prefsFlow.value[beanKey])
    }

    @Test
    fun `probeAndAutoSelect marks negative latency failed when another profile succeeds`() = runTest {
        val prefsFlow = MutableStateFlow<Preferences>(mutablePreferencesOf())
        val dataStore = flowDataStore(prefsFlow)
        val dao = FakeProxyProfileDao()
        val failed = makeProfile(id = 1L, host = "failed.example", port = 443)
        val successful = makeProfile(id = 2L, host = "ok.example", port = 443)

        SingboxProbeService(
            dao,
            dataStore,
            FakeProfileProbe(mapOf("failed.example:443" to -5, "ok.example:443" to 33)),
        ).probeAndAutoSelect(listOf(failed, successful))

        assertEquals(SingboxProbeService.LATENCY_FAILED, dao.latencies[1L])
        assertEquals(33, dao.latencies[2L])
        assertEquals(2L, prefsFlow.value[selectedProfileKey])
    }

    @Test
    fun `probeAndAutoSelect selects fastest successful profile and writes bean blob`() = runTest {
        val prefsFlow = MutableStateFlow<Preferences>(mutablePreferencesOf())
        val dataStore = flowDataStore(prefsFlow)
        val dao = FakeProxyProfileDao()
        val slower = makeProfile(id = 1L, host = "slow.example", port = 443)
        val faster = makeProfile(id = 2L, host = "fast.example", port = 443)

        SingboxProbeService(
            dao,
            dataStore,
            FakeProfileProbe(mapOf("slow.example:443" to 100, "fast.example:443" to 10)),
        ).probeAndAutoSelect(listOf(slower, faster))

        assertEquals(2L, prefsFlow.value[selectedProfileKey])
        assertTrue(faster.beanBlob.contentEquals(prefsFlow.value[beanKey]))
        assertEquals(10, dao.latencies[2L])
    }

    @Test
    fun `probeAndAutoSelect can update latency without changing manual selection`() = runTest {
        val prefsFlow = MutableStateFlow<Preferences>(mutablePreferencesOf(selectedProfileKey to 99L))
        val dataStore = flowDataStore(prefsFlow)
        val dao = FakeProxyProfileDao()
        val profile = makeProfile(id = 2L, host = "fresh.example", port = 443)

        SingboxProbeService(
            dao,
            dataStore,
            FakeProfileProbe(mapOf("fresh.example:443" to 12)),
        ).probeAndAutoSelect(
            profiles = listOf(profile),
            updateManualSelection = false,
        )

        assertEquals(99L, prefsFlow.value[selectedProfileKey])
        assertNull(prefsFlow.value[beanKey])
        assertEquals(12, dao.latencies[2L])
    }

    @Test
    fun `probeAndAutoSelect reports testing false when runtime skip short-circuits profile`() = runTest {
        val prefsFlow = MutableStateFlow<Preferences>(mutablePreferencesOf())
        val dataStore = flowDataStore(prefsFlow)
        val dao = FakeProxyProfileDao()
        val events = mutableListOf<Pair<Long, Boolean>>()
        val profile = makeProfile(id = 5L, host = "busy.example", port = 443)

        SingboxProbeService(
            dao,
            dataStore,
            FakeProfileProbe(mapOf("busy.example:443" to LATENCY_SKIPPED_ACTIVE_RUNTIME)),
        ).probeAndAutoSelect(
            listOf(profile),
            onProfileTestingChanged = { id, testing -> events += id to testing },
        )

        assertEquals(listOf(5L to true, 5L to false), events)
        assertEquals(SingboxProbeService.LATENCY_FAILED, dao.latencies[5L])
        assertEquals(SingboxProbeService.PROBE_ERROR_RUNTIME_BUSY, dao.errors[5L])
    }

    @Test
    fun `probeAndAutoSelect cancellation stops before next profile`() = runTest {
        val prefsFlow = MutableStateFlow<Preferences>(mutablePreferencesOf())
        val dataStore = flowDataStore(prefsFlow)
        val dao = FakeProxyProfileDao()
        val first = makeProfile(id = 1L, host = "first.example", port = 443)
        val second = makeProfile(id = 2L, host = "second.example", port = 443)
        val probe = SlowProfileProbe()

        val job = launch {
            SingboxProbeService(dao, dataStore, probe).probeAndAutoSelect(listOf(first, second))
        }
        probe.started.await()
        job.cancel()
        job.join()

        assertTrue(probe.calls.get() in 1..2)
        assertEquals(
            mapOf(
                first.id to SingboxProbeService.LATENCY_FAILED,
                second.id to SingboxProbeService.LATENCY_FAILED,
            ),
            dao.latencies,
        )
        assertEquals(
            mapOf(
                first.id to SingboxProbeService.PROBE_ERROR_CANCELLED,
                second.id to SingboxProbeService.PROBE_ERROR_CANCELLED,
            ),
            dao.errors,
        )
        assertNull(prefsFlow.value[selectedProfileKey])
    }
}
