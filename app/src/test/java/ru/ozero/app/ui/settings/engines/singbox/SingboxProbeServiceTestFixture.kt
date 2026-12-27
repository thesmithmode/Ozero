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

abstract class SingboxProbeServiceTestFixture {
    companion object {
        protected val knownProfiles = ConcurrentHashMap<Long, ProxyProfile>()
    }

    protected val selectedProfileKey = longPreferencesKey("singbox_selected_profile_id")
    protected val beanKey = byteArrayPreferencesKey("singbox_vless_bean")
    protected val dnsServersKey = stringSetPreferencesKey("singbox_dns_servers")

    protected fun protectorSocket(fd: Int): ParcelFileDescriptor {
        val socket = mockk<ParcelFileDescriptor>(relaxed = true)
        every { socket.fd } returns fd
        return socket
    }

    protected fun makeProfile(
        id: Long,
        host: String,
        port: Int,
        type: String = "tcp",
    ): ProxyProfile =
        ProxyProfile(
            id = id,
            groupId = 1L,
            name = host,
            beanBlob = KryoSerializer.serialize(
                VLESSBean().apply {
                    uuid = "12345678-1234-1234-1234-123456789abc"
                    serverAddress = host
                    serverPort = port
                    this.type = type
                },
            ),
            protocolType = SingboxEngine.PROTOCOL_VLESS,
        ).also { knownProfiles[it.id] = it }

    protected fun flowDataStore(prefsFlow: MutableStateFlow<Preferences>): DataStore<Preferences> =
        object : DataStore<Preferences> {
            override val data: Flow<Preferences> = prefsFlow

            override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
                val updated = transform(prefsFlow.value)
                prefsFlow.value = updated
                return updated
            }
        }

    protected class FakeProxyProfileDao : ProxyProfileDao {
        val latencies = ConcurrentHashMap<Long, Int>()
        val errors = ConcurrentHashMap<Long, String>()

        init {
            knownProfiles.clear()
        }

        override suspend fun updateProbeResult(id: Long, latency: Int, probeError: String?, lastProbeAt: Long) {
            latencies[id] = latency
            if (probeError == null) {
                errors.remove(id)
            } else {
                errors[id] = probeError
            }
        }

        override suspend fun updateProbeResultIfCurrent(
            id: Long,
            protocolType: Int,
            beanBlob: ByteArray,
            latency: Int,
            probeError: String?,
            lastProbeAt: Long,
        ): Int {
            val current = knownProfiles[id] ?: return 0
            if (current.protocolType != protocolType || !current.beanBlob.contentEquals(beanBlob)) return 0
            updateProbeResult(id, latency, probeError, lastProbeAt)
            return 1
        }

        override suspend fun insert(profile: ProxyProfile): Long = profile.id
        override suspend fun insertAll(profiles: List<ProxyProfile>) = Unit
        override suspend fun insertAllIgnoringConflicts(profiles: List<ProxyProfile>): List<Long> =
            profiles.map { it.id.takeIf { id -> id != 0L } ?: 1L }
        override suspend fun getById(id: Long): ProxyProfile? = knownProfiles[id]
        override fun getByIdFlow(id: Long): Flow<ProxyProfile?> = MutableStateFlow(null)
        override fun getAllFlow(): Flow<List<ProxyProfile>> = MutableStateFlow(emptyList())
        override fun getAllLimitedFlow(limit: Int): Flow<List<ProxyProfile>> = MutableStateFlow(emptyList())
        override fun getAutoCandidatesFlow(limit: Int): Flow<List<ProxyProfile>> = MutableStateFlow(emptyList())
        override fun getByGroupIdFlow(groupId: Long): Flow<List<ProxyProfile>> = MutableStateFlow(emptyList())
        override fun getByGroupIdLimitedFlow(groupId: Long, limit: Int): Flow<List<ProxyProfile>> =
            MutableStateFlow(emptyList())
        override suspend fun getByGroupId(groupId: Long): List<ProxyProfile> = emptyList()
        override suspend fun getByGroupIdLimited(groupId: Long, limit: Int): List<ProxyProfile> = emptyList()
        override suspend fun getAutoCandidatesByGroupId(groupId: Long, limit: Int): List<ProxyProfile> =
            emptyList()
        override suspend fun deleteByGroupId(groupId: Long) = Unit
        override suspend fun getIdsByGroupId(groupId: Long): List<Long> = emptyList()
        override suspend fun deleteByIds(ids: List<Long>) = Unit
        override suspend fun replaceForGroup(groupId: Long, profiles: List<ProxyProfile>) = Unit
        override suspend fun countByGroupId(groupId: Long): Int = 0
        override suspend fun update(profile: ProxyProfile) = Unit
        override suspend fun delete(profile: ProxyProfile) = Unit
    }

    protected class FakeProfileProbe(
        private val latenciesByAddress: Map<String, Int>,
    ) : SingboxProfileProbe {
        override suspend fun probeLatencyMs(bean: AbstractBean, settings: SingboxProfileProbeSettings): Int =
            latenciesByAddress[bean.displayAddress()] ?: SingboxProbeService.LATENCY_FAILED
    }

    protected class TimeoutRecordingProfileProbe : SingboxProfileProbe {
        val timeouts = mutableListOf<Int>()
        override suspend fun probeLatencyMs(bean: AbstractBean, settings: SingboxProfileProbeSettings): Int {
            timeouts += settings.timeoutMs
            return 12
        }
    }

    protected class SettingsRecordingProfileProbe : SingboxProfileProbe {
        val settings = mutableListOf<SingboxProfileProbeSettings>()
        override suspend fun probeLatencyMs(bean: AbstractBean, settings: SingboxProfileProbeSettings): Int {
            this.settings += settings
            return 19
        }
    }

    protected class TrackingProfileProbe : SingboxProfileProbe {
        override suspend fun probeLatencyMs(bean: AbstractBean, settings: SingboxProfileProbeSettings): Int {
            delay(10)
            return 1
        }
    }

    protected class TrackingBatchProfileProbe : SingboxProfileProbe, SingboxBatchProfileProbe {
        val startCount = AtomicInteger(0)
        val stopCount = AtomicInteger(0)
        val legacyCalls = AtomicInteger(0)
        val maxConcurrentTargets = AtomicInteger(0)
        val batchSizes = mutableListOf<Int>()

        override suspend fun probeLatencyMs(bean: AbstractBean, settings: SingboxProfileProbeSettings): Int {
            legacyCalls.incrementAndGet()
            return SingboxProbeService.LATENCY_FAILED
        }

        override suspend fun probeBatch(
            targets: List<SingboxProfileProbeTarget>,
            settings: SingboxProfileProbeSettings,
            onTargetStarted: (Long) -> Unit,
            onTargetCompleted: suspend (Long, SingboxProbeOutcome) -> Unit,
        ): Map<Long, SingboxProbeOutcome> {
            startCount.incrementAndGet()
            batchSizes += targets.size
            maxConcurrentTargets.updateAndGet { previous -> maxOf(previous, targets.size) }
            return try {
                delay(10)
                targets.associate { target ->
                    onTargetStarted(target.profileId)
                    val outcome = SingboxProbeOutcome.Success(target.profileId.toInt())
                    onTargetCompleted(target.profileId, outcome)
                    target.profileId to outcome
                }
            } finally {
                stopCount.incrementAndGet()
            }
        }
    }

    protected class ActiveRuntimeBatchProfileProbe : SingboxProfileProbe, SingboxBatchProfileProbe {
        val batchCalls = AtomicInteger(0)
        val startCount = AtomicInteger(0)
        val stopCount = AtomicInteger(0)

        override suspend fun probeLatencyMs(bean: AbstractBean, settings: SingboxProfileProbeSettings): Int =
            LATENCY_SKIPPED_ACTIVE_RUNTIME

        override suspend fun probeBatch(
            targets: List<SingboxProfileProbeTarget>,
            settings: SingboxProfileProbeSettings,
            onTargetStarted: (Long) -> Unit,
            onTargetCompleted: suspend (Long, SingboxProbeOutcome) -> Unit,
        ): Map<Long, SingboxProbeOutcome> {
            batchCalls.incrementAndGet()
            return targets.associate { target -> target.profileId to SingboxProbeOutcome.SkippedActiveRuntime }
        }
    }

    protected class DelayingProfileProbe(
        private val delayMs: Long,
    ) : SingboxProfileProbe {
        override suspend fun probeLatencyMs(bean: AbstractBean, settings: SingboxProfileProbeSettings): Int {
            delay(delayMs)
            return 1
        }
    }

    protected class CountingProfileProbe : SingboxProfileProbe {
        val calls = AtomicInteger(0)
        override suspend fun probeLatencyMs(bean: AbstractBean, settings: SingboxProfileProbeSettings): Int {
            calls.incrementAndGet()
            return 1
        }
    }

    protected class SlowProfileProbe : SingboxProfileProbe {
        val calls = AtomicInteger(0)
        val started = CompletableDeferred<Unit>()
        override suspend fun probeLatencyMs(bean: AbstractBean, settings: SingboxProfileProbeSettings): Int {
            calls.incrementAndGet()
            if (!started.isCompleted) started.complete(Unit)
            delay(10_000)
            return 1
        }
    }

    protected class StaticSettingsRepository(model: SettingsModel) : SettingsRepository {
        override val settings: Flow<SettingsModel> = flowOf(model)
        override suspend fun setSplitMode(mode: SplitTunnelMode) = Unit
        override suspend fun setIpv6Enabled(enabled: Boolean) = Unit
        override suspend fun setAutoStart(enabled: Boolean) = Unit
        override suspend fun setManualEngine(engine: EngineId?) = Unit
        override suspend fun setUrnetworkEnabled(enabled: Boolean) = Unit
        override suspend fun setUrnetworkJwt(jwt: String?) = Unit
        override suspend fun setUrnetworkCountryCode(code: String?) = Unit
        override suspend fun setByedpiWinningArgs(args: String?) = Unit
        override suspend fun setByedpiDefaultAccepted(accepted: Boolean) = Unit
        override suspend fun setByedpiUseUiMode(enabled: Boolean) = Unit
        override suspend fun setByedpiUiSettings(settings: ByeDpiUiSettings) = Unit
        override suspend fun setCustomDnsServers(servers: List<String>) = Unit
        override suspend fun setHostsMode(mode: HostsMode) = Unit
        override suspend fun setHosts(hosts: List<String>) = Unit
        override suspend fun setUiLocaleTag(tag: String?) = Unit
        override suspend fun setAppMode(mode: AppMode) = Unit
        override suspend fun setKillswitchEnabled(enabled: Boolean) = Unit
        override suspend fun setAlwaysOnBannerDismissed(dismissed: Boolean) = Unit
        override suspend fun setTrafficMode(mode: TrafficMode) = Unit
    }
}
