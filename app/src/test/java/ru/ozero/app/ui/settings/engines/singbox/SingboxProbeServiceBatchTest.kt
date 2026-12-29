package ru.ozero.app.ui.settings.engines.singbox

import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.mutablePreferencesOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginesingbox.SingboxCandidateMemory
import ru.ozero.enginesingbox.SingboxNetworkSnapshot
import ru.ozero.singboxconfig.PersistedProtocol
import ru.ozero.singboxfmt.EnterpriseVpnBean
import ru.ozero.singboxfmt.AbstractBean
import ru.ozero.singboxfmt.KryoSerializer
import ru.ozero.singboxroom.entity.ProxyProfile
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SingboxProbeServiceBatchTest : SingboxProbeServiceTestFixture() {

    @Test
    fun `batch checks skip manual endpoints and still probe ordinary profiles`() = runTest {
        val prefs = MutableStateFlow<Preferences>(mutablePreferencesOf())
        val dao = FakeProxyProfileDao()
        val manual = ProxyProfile(
            id = 910L, groupId = 1L, name = "manual",
            protocolType = PersistedProtocol.ENTERPRISE_VPN.id,
            beanBlob = KryoSerializer.serialize(
                EnterpriseVpnBean().apply {
                    protocol = "ikev2"
                    serverAddress = "192.0.2.1"
                    serverPort = 500
                    serverName = "vpn.example.org"
                    username = "user"
                    password = "password"
                },
            ),
        )
        knownProfiles[manual.id] = manual
        val ordinary = makeProfile(911L, "valid.example", 443)
        val probe = SettingsRecordingProfileProbe()
        val completed = mutableListOf<Long>()
        SingboxProbeService(dao, flowDataStore(prefs), probe).probeAndAutoSelect(
            profiles = listOf(manual, ordinary), onProfileCompleted = { completed += it },
        )
        assertEquals(1, probe.settings.size)
        assertEquals(listOf(manual.id, ordinary.id), completed)
        assertNull(dao.latencies[manual.id])
        assertEquals(ordinary.id, prefs.value[selectedProfileKey])
    }

    @Test
    fun `batch probe keeps explicitly selected manual endpoint even when it is outside the batch`() = runTest {
        val dao = FakeProxyProfileDao()
        val manual = ProxyProfile(
            id = 912L, groupId = 1L, name = "manual",
            protocolType = PersistedProtocol.ENTERPRISE_VPN.id,
            beanBlob = KryoSerializer.serialize(
                EnterpriseVpnBean().apply {
                    protocol = "ikev2"
                    serverAddress = "192.0.2.1"
                    serverPort = 500
                    serverName = "vpn.example.org"
                    username = "user"
                    password = "password"
                },
            ),
        )
        knownProfiles[manual.id] = manual
        val prefs = MutableStateFlow<Preferences>(
            mutablePreferencesOf(
                selectedProfileKey to manual.id, beanKey to manual.beanBlob,
            ),
        )
        val ordinary = makeProfile(913L, "valid.example", 443)
        SingboxProbeService(dao, flowDataStore(prefs), FakeProfileProbe(mapOf("valid.example:443" to 1)))
            .probeAndAutoSelect(listOf(ordinary))
        assertEquals(manual.id, prefs.value[selectedProfileKey])
        assertTrue(prefs.value[beanKey]!!.contentEquals(manual.beanBlob))
        assertEquals(1, dao.latencies[ordinary.id])
    }

    @Test
    fun `batch probe does not replace a damaged selected manual endpoint`() = runTest {
        val dao = FakeProxyProfileDao()
        val manual = ProxyProfile(
            id = 914L, groupId = 1L, name = "manual",
            protocolType = PersistedProtocol.LOCAL_PROXY.id,
            beanBlob = byteArrayOf(1, 2, 3),
        )
        knownProfiles[manual.id] = manual
        val prefs = MutableStateFlow<Preferences>(
            mutablePreferencesOf(
                selectedProfileKey to manual.id, beanKey to manual.beanBlob,
            ),
        )
        val ordinary = makeProfile(915L, "valid.example", 443)
        SingboxProbeService(dao, flowDataStore(prefs), FakeProfileProbe(mapOf("valid.example:443" to 1)))
            .probeAndAutoSelect(listOf(ordinary))
        assertEquals(manual.id, prefs.value[selectedProfileKey])
        assertTrue(prefs.value[beanKey]!!.contentEquals(manual.beanBlob))
    }

    @Test
    fun `probeAndAutoSelect limits active profile probes and reports per profile testing state`() = runTest {
        val prefsFlow = MutableStateFlow<Preferences>(mutablePreferencesOf())
        val dataStore = flowDataStore(prefsFlow)
        val dao = FakeProxyProfileDao()
        val profiles = (1L..25L).map { id -> makeProfile(id = id, host = "probe-$id.example", port = 443) }
        val testingNow = AtomicInteger(0)
        val maxTestingNow = AtomicInteger(0)
        val testedIds = ConcurrentHashMap.newKeySet<Long>()

        SingboxProbeService(dao, dataStore, TrackingProfileProbe())
            .probeAndAutoSelect(profiles, onProfileTestingChanged = { profileId, isTesting ->
                if (isTesting) {
                    testedIds.add(profileId)
                    val current = testingNow.incrementAndGet()
                    maxTestingNow.updateAndGet { previous -> maxOf(previous, current) }
                } else {
                    testingNow.decrementAndGet()
                }
            })

        assertEquals(profiles.map { it.id }.toSet(), testedIds)
        assertTrue(
            maxTestingNow.get() in 2..SingboxProbeService.MAX_CONCURRENT_PROFILE_PROBES,
            "profile testing UI state must stay inside the bounded probe batch",
        )
    }

    @Test
    fun `probeAndAutoSelect bounds each runtime batch to fifty targets`() = runTest {
        val prefsFlow = MutableStateFlow<Preferences>(mutablePreferencesOf())
        val dataStore = flowDataStore(prefsFlow)
        val dao = FakeProxyProfileDao()
        val profiles = (1L..125L).map { id -> makeProfile(id, "batch-$id.example", 443) }
        val probe = TrackingBatchProfileProbe()

        SingboxProbeService(dao, dataStore, probe).probeAndAutoSelect(profiles)

        assertEquals(listOf(50, 50, 25), probe.batchSizes)
        assertEquals(3, probe.startCount.get())
        assertEquals(3, probe.stopCount.get())
        assertEquals(50, probe.maxConcurrentTargets.get())
        assertEquals(0, probe.legacyCalls.get())
        assertEquals(profiles.map { it.id }.toSet(), dao.latencies.keys)
    }

    @Test
    fun `probeAndAutoSelect records terminal failures when batch probe throws`() = runTest {
        val prefsFlow = MutableStateFlow<Preferences>(mutablePreferencesOf())
        val dao = FakeProxyProfileDao()
        val profiles = listOf(
            makeProfile(id = 1L, host = "failure-first.example", port = 443),
            makeProfile(id = 2L, host = "failure-second.example", port = 443),
        )
        val probe = object : SingboxProfileProbe, SingboxBatchProfileProbe {
            override suspend fun probeLatencyMs(bean: AbstractBean, settings: SingboxProfileProbeSettings): Int =
                SingboxProbeService.LATENCY_FAILED

            override suspend fun probeBatch(
                targets: List<SingboxProfileProbeTarget>,
                settings: SingboxProfileProbeSettings,
                onTargetStarted: (Long) -> Unit,
                onTargetCompleted: suspend (Long, SingboxProbeOutcome) -> Unit,
            ): Map<Long, SingboxProbeOutcome> = error("batch failed")
        }

        SingboxProbeService(dao, flowDataStore(prefsFlow), probe).probeAndAutoSelect(profiles)

        assertEquals(profiles.associate { it.id to SingboxProbeService.LATENCY_FAILED }, dao.latencies)
        assertEquals(profiles.associate { it.id to SingboxProbeService.PROBE_ERROR_FAILED }, dao.errors)
        assertNull(prefsFlow.value[selectedProfileKey])
    }

    @Test
    fun `batch failure retains completed result but does not confirm candidate history`() = runTest {
        val dao = FakeProxyProfileDao()
        val first = makeProfile(41L, "first.example", 443)
        val second = makeProfile(42L, "second.example", 443)
        val prefs = MutableStateFlow<Preferences>(mutablePreferencesOf())
        val memory = SingboxCandidateMemory { SingboxNetworkSnapshot("wifi", 1) }
        val events = mutableListOf<Pair<Long, Boolean>>()
        val completed = mutableListOf<Long>()
        val probe = object : SingboxProfileProbe, SingboxBatchProfileProbe {
            override suspend fun probeLatencyMs(bean: AbstractBean, settings: SingboxProfileProbeSettings): Int =
                error("unexpected legacy probe")

            override suspend fun probeBatch(
                targets: List<SingboxProfileProbeTarget>,
                settings: SingboxProfileProbeSettings,
                onTargetStarted: (Long) -> Unit,
                onTargetCompleted: suspend (Long, SingboxProbeOutcome) -> Unit,
            ): Map<Long, SingboxProbeOutcome> {
                onTargetStarted(second.id)
                onTargetCompleted(second.id, SingboxProbeOutcome.Success(12))
                throw IllegalStateException("batch failed")
            }
        }

        SingboxProbeService(dao, flowDataStore(prefs), probe, candidateMemory = memory).probeAndAutoSelect(
            listOf(first, second),
            onProfileTestingChanged = { id, testing -> events += id to testing },
            onProfileCompleted = { completed += it },
        )

        assertEquals(12, dao.latencies[second.id])
        assertEquals(SingboxProbeService.LATENCY_FAILED, dao.latencies[first.id])
        assertEquals(SingboxProbeService.PROBE_ERROR_FAILED, dao.errors[first.id])
        assertEquals(second.id, prefs.value[selectedProfileKey])
        assertEquals(listOf(second.id to true, second.id to false, first.id to false), events)
        assertEquals(listOf(second.id, first.id), completed)
        assertEquals(listOf(first), memory.prioritize(listOf(first, second), 1, false))
    }

    @Test
    fun `probeAndAutoSelect passes configured timeout to profile probe`() = runTest {
        val prefsFlow = MutableStateFlow<Preferences>(
            mutablePreferencesOf(SingboxProbeService.PROBE_TIMEOUT_MS_KEY to 10_000),
        )
        val dataStore = flowDataStore(prefsFlow)
        val dao = FakeProxyProfileDao()
        val probe = TimeoutRecordingProfileProbe()
        val profile = makeProfile(id = 10L, host = "timeout.example", port = 443)

        SingboxProbeService(dao, dataStore, probe).probeAndAutoSelect(listOf(profile))

        assertEquals(listOf(10_000), probe.timeouts)
        assertEquals(12, dao.latencies[10L])
    }

    @Test
    fun `probeAndAutoSelect applies timeout to the whole profile check`() = runTest {
        val prefsFlow = MutableStateFlow<Preferences>(
            mutablePreferencesOf(SingboxProbeService.PROBE_TIMEOUT_MS_KEY to 1_000),
        )
        val dataStore = flowDataStore(prefsFlow)
        val dao = FakeProxyProfileDao()
        val profile = makeProfile(id = 12L, host = "slow-timeout.example", port = 443)

        SingboxProbeService(dao, dataStore, DelayingProfileProbe(delayMs = 2_000))
            .probeAndAutoSelect(listOf(profile))

        assertEquals(SingboxProbeService.LATENCY_FAILED, dao.latencies[12L])
        assertEquals(SingboxProbeService.PROBE_ERROR_TIMEOUT, dao.errors[12L])
        assertNull(prefsFlow.value[selectedProfileKey])
    }

    @Test
    fun `probeAndAutoSelect passes sorted DNS and global IPv6 to profile probe`() = runTest {
        val prefsFlow = MutableStateFlow<Preferences>(
            mutablePreferencesOf(
                dnsServersKey to setOf("9.9.9.9", "149.112.112.112", "1.1.1.1"),
            ),
        )
        val dataStore = flowDataStore(prefsFlow)
        val dao = FakeProxyProfileDao()
        val probe = SettingsRecordingProfileProbe()
        val profile = makeProfile(id = 11L, host = "dns.example", port = 443)
        val settingsRepository = StaticSettingsRepository(SettingsModel(ipv6Enabled = true))

        SingboxProbeService(dao, dataStore, probe, settingsRepository).probeAndAutoSelect(listOf(profile))

        assertEquals(listOf("1.1.1.1", "149.112.112.112", "9.9.9.9"), probe.settings.single().dnsServers)
        assertTrue(probe.settings.single().ipv6Enabled)
        assertEquals(19, dao.latencies[11L])
    }

    @Test
    fun `batch probe persists a server result before the batch finishes`() = runTest {
        val prefsFlow = MutableStateFlow<Preferences>(mutablePreferencesOf())
        val dataStore = flowDataStore(prefsFlow)
        val dao = FakeProxyProfileDao()
        val profiles = listOf(
            makeProfile(id = 31L, host = "first-live.example", port = 443),
            makeProfile(id = 32L, host = "second-live.example", port = 443),
        )
        val firstCompleted = CompletableDeferred<Unit>()
        val releaseBatch = CompletableDeferred<Unit>()
        val probe = object : SingboxProfileProbe, SingboxBatchProfileProbe {
            override suspend fun probeLatencyMs(bean: AbstractBean, settings: SingboxProfileProbeSettings): Int = 12

            override suspend fun probeBatch(
                targets: List<SingboxProfileProbeTarget>,
                settings: SingboxProfileProbeSettings,
                onTargetStarted: (Long) -> Unit,
                onTargetCompleted: suspend (Long, SingboxProbeOutcome) -> Unit,
            ): Map<Long, SingboxProbeOutcome> {
                val first = targets.first()
                val firstOutcome = SingboxProbeOutcome.Success(18)
                onTargetStarted(first.profileId)
                onTargetCompleted(first.profileId, firstOutcome)
                firstCompleted.complete(Unit)
                releaseBatch.await()
                return targets.associate { target ->
                    target.profileId to if (target.profileId == first.profileId) {
                        firstOutcome
                    } else {
                        SingboxProbeOutcome.Success(27)
                    }
                }
            }
        }

        val job = launch {
            SingboxProbeService(dao, dataStore, probe).probeAndAutoSelect(
                profiles,
                onProfileCompleted = { profileId ->
                    if (profileId == profiles.first().id) firstCompleted.complete(Unit)
                },
            )
        }
        firstCompleted.await()

        assertEquals(18, dao.latencies[profiles.first().id])
        assertTrue(job.isActive)

        releaseBatch.complete(Unit)
        job.join()

        assertEquals(mapOf(31L to 18, 32L to 27), dao.latencies)
    }
}
