package ru.ozero.app.ui.settings.engines.singbox

import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.mutablePreferencesOf
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.SettingsRepository
import ru.ozero.enginesingbox.RoutedProbeResult
import ru.ozero.enginesingbox.SingboxCandidateMemory
import ru.ozero.enginesingbox.SingboxNetworkSnapshot
import ru.ozero.singboxfmt.AbstractBean
import kotlin.test.assertEquals

class SingboxProbeHistoryTest : SingboxProbeServiceTestFixture() {
    @Test
    fun `failure without identified network does not exclude candidate later`() = runTest {
        val dao = FakeProxyProfileDao()
        val profiles = listOf(makeProfile(1, "first.example", 443), makeProfile(2, "second.example", 443))
        var network: Any? = null
        val memory = SingboxCandidateMemory { SingboxNetworkSnapshot(network, 1) }
        val probe = BatchProbe().apply {
            observed = RoutedProbeResult.Reason.REMOTE_CLOSED.profileProbeFailure()
            finalResult = observed
        }
        val prefs = MutableStateFlow<Preferences>(mutablePreferencesOf())
        val service = SingboxProbeService(dao, flowDataStore(prefs), probe, candidateMemory = memory)

        service.probeAndAutoSelect(listOf(profiles.last()), updateManualSelection = false)
        network = "wifi"

        assertEquals(SingboxProbeService.LATENCY_FAILED, dao.latencies[profiles.last().id])
        assertEquals(SingboxProbeService.PROBE_ERROR_FAILED, dao.errors[profiles.last().id])
        assertEquals(profiles, memory.prioritize(profiles, 2, false))
    }

    @Test
    fun `ipv6 change during probe prevents stale failure from excluding candidate`() = runTest {
        val dao = FakeProxyProfileDao()
        val profiles = listOf(makeProfile(1, "first.example", 443), makeProfile(2, "second.example", 443))
        val memory = SingboxCandidateMemory { SingboxNetworkSnapshot("wifi", 1) }
        val settingsFlow = MutableStateFlow(SettingsModel(ipv6Enabled = false))
        val repository = mockk<SettingsRepository> { every { settings } returns settingsFlow }
        val probe = BatchProbe().apply {
            observed = RoutedProbeResult.Reason.REMOTE_CLOSED.profileProbeFailure()
            finalResult = observed
            beforeReturn = { settingsFlow.value = SettingsModel(ipv6Enabled = true) }
        }
        val prefs = MutableStateFlow<Preferences>(mutablePreferencesOf())
        val service = SingboxProbeService(dao, flowDataStore(prefs), probe, repository, candidateMemory = memory)

        service.probeAndAutoSelect(listOf(profiles.last()), updateManualSelection = false)

        assertEquals(SingboxProbeService.LATENCY_FAILED, dao.latencies[profiles.last().id])
        assertEquals(SingboxProbeService.PROBE_ERROR_FAILED, dao.errors[profiles.last().id])
        assertEquals(profiles, memory.prioritize(profiles, 2, false))
        assertEquals(profiles, memory.prioritize(profiles, 2, true))
    }

    @Test
    fun `confirmed failure pauses candidate until history expires or memory is recreated`() = runTest {
        val dao = FakeProxyProfileDao()
        val profiles = listOf(makeProfile(1, "first.example", 443), makeProfile(2, "second.example", 443))
        var now = 0L
        val memory = SingboxCandidateMemory(clock = { now }) { SingboxNetworkSnapshot("wifi", 1) }
        val probe = BatchProbe().apply {
            observed = RoutedProbeResult.Reason.REMOTE_CLOSED.profileProbeFailure()
            finalResult = observed
        }
        val service = SingboxProbeService(
            dao,
            flowDataStore(MutableStateFlow<Preferences>(mutablePreferencesOf())),
            probe,
            candidateMemory = memory,
        )

        service.probeAndAutoSelect(listOf(profiles.last()), updateManualSelection = false)

        assertEquals(listOf(profiles.first()), memory.prioritize(profiles, 2, false))
        val recreated = SingboxCandidateMemory(clock = { now }) { SingboxNetworkSnapshot("wifi", 1) }
        assertEquals(profiles, recreated.prioritize(profiles, 2, false))
        now = 599_999_999_999L
        assertEquals(listOf(profiles.first()), memory.prioritize(profiles, 2, false))
        now = 600_000_000_000L
        assertEquals(profiles, memory.prioritize(profiles, 2, false))
    }

    @Test
    fun `successful retry clears confirmed failure and restores auto candidate`() = runTest {
        val dao = FakeProxyProfileDao()
        val profiles = (1L..51L).map { makeProfile(it, "node$it.example", 443) }
        val memory = SingboxCandidateMemory { SingboxNetworkSnapshot("wifi", 1) }
        val probe = BatchProbe().apply {
            observed = RoutedProbeResult.Reason.REMOTE_CLOSED.profileProbeFailure()
            finalResult = observed
        }
        val service = SingboxProbeService(
            dao,
            flowDataStore(MutableStateFlow<Preferences>(mutablePreferencesOf())),
            probe,
            candidateMemory = memory,
        )

        service.probeAndAutoSelect(listOf(profiles.last()), updateManualSelection = false)
        assertEquals(profiles.take(50), memory.prioritize(profiles, 50, false))

        probe.observed = SingboxProbeOutcome.Success(10)
        probe.finalResult = probe.observed
        service.probeAndAutoSelect(listOf(profiles.last()), updateManualSelection = false)
        assertEquals(profiles.last(), memory.prioritize(profiles, 50, false).first())
    }

    @Test
    fun `only final routed failure releases the fiftieth auto slot`() = runTest {
        val dao = FakeProxyProfileDao()
        val profiles = (1L..51L).map { makeProfile(it, "node$it.example", 443) }
        val memory = SingboxCandidateMemory { SingboxNetworkSnapshot("wifi", 1) }
        val prefs = MutableStateFlow<Preferences>(mutablePreferencesOf())
        val probe = BatchProbe()
        val service = SingboxProbeService(dao, flowDataStore(prefs), probe, candidateMemory = memory)
        suspend fun checkLast() {
            service.probeAndAutoSelect(listOf(profiles.last()), updateManualSelection = false)
        }
        checkLast()
        assertEquals(profiles.last(), memory.prioritize(profiles, 50, false).first())
        probe.observed = RoutedProbeResult.Reason.REMOTE_CLOSED.profileProbeFailure()
        probe.finalResult = SingboxProbeOutcome.Failure(SingboxProbeService.PROBE_ERROR_PROCESS_DIED)
        checkLast()
        assertEquals(profiles.last(), memory.prioritize(profiles, 50, false).first())
        probe.finalResult = RoutedProbeResult.Reason.SOCKS_NOT_READY.profileProbeFailure()
        checkLast()
        assertEquals(profiles.last(), memory.prioritize(profiles, 50, false).first())
        probe.finalResult = probe.observed
        checkLast()
        assertEquals(profiles.take(50), memory.prioritize(profiles, 50, false))
        assertEquals(profiles.take(50), memory.prioritize(profiles, 51, false))
    }

    private class BatchProbe : SingboxProfileProbe, SingboxBatchProfileProbe {
        var observed: SingboxProbeOutcome = SingboxProbeOutcome.Success(10)
        var finalResult = observed
        var beforeReturn: () -> Unit = {}

        override suspend fun probeLatencyMs(bean: AbstractBean, settings: SingboxProfileProbeSettings): Int =
            error("expected batch probe")

        override suspend fun probeBatch(
            targets: List<SingboxProfileProbeTarget>,
            settings: SingboxProfileProbeSettings,
            onTargetStarted: (Long) -> Unit,
            onTargetCompleted: suspend (Long, SingboxProbeOutcome) -> Unit,
        ): Map<Long, SingboxProbeOutcome> {
            val id = targets.single().profileId
            onTargetStarted(id)
            onTargetCompleted(id, observed)
            beforeReturn()
            return mapOf(id to finalResult)
        }
    }
}
