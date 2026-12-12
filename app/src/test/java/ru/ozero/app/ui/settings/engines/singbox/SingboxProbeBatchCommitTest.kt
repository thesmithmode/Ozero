package ru.ozero.app.ui.settings.engines.singbox

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.singboxfmt.AbstractBean
import ru.ozero.singboxfmt.KryoSerializer
import ru.ozero.singboxfmt.VLESSBean
import ru.ozero.singboxroom.dao.ProxyProfileDao
import ru.ozero.singboxroom.entity.ProxyProfile
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class SingboxProbeBatchCommitTest {
    private val dao = mockk<ProxyProfileDao>()
    private val prefs = mockk<DataStore<Preferences>> { every { data } returns flowOf(emptyPreferences()) }
    private val profile = ProxyProfile(
        id = 12L, groupId = 3L, name = "test", protocolType = 0,
        beanBlob = KryoSerializer.serialize(
            VLESSBean().apply {
                uuid = "12345678-1234-1234-1234-123456789abc"
                serverAddress = "192.0.2.1"
                serverPort = 443
                type = "tcp"
            },
        ),
    )
    private val dispatcher = StandardTestDispatcher()
    private val writes = mutableListOf<Pair<Int, String?>>()
    private val completed = mutableListOf<Long>()
    private val transitions = mutableListOf<Pair<Long, Boolean>>()

    private fun service(
        action: suspend (
            (Long) -> Unit,
            suspend (Long, SingboxProbeOutcome) -> Unit,
        ) -> Map<Long, SingboxProbeOutcome>,
    ): SingboxProbeService {
        val batch = object : SingboxProfileProbe, SingboxBatchProfileProbe {
            override suspend fun probeLatencyMs(bean: AbstractBean, settings: SingboxProfileProbeSettings): Int =
                error("Batch support expected")

            override suspend fun probeBatch(
                targets: List<SingboxProfileProbeTarget>,
                settings: SingboxProfileProbeSettings,
                onTargetStarted: (Long) -> Unit,
                onTargetCompleted: suspend (Long, SingboxProbeOutcome) -> Unit,
            ): Map<Long, SingboxProbeOutcome> = action(onTargetStarted, onTargetCompleted)
        }
        return SingboxProbeService(dao, prefs, batch, probeDispatcher = dispatcher)
    }

    private fun persistAfter(failures: Int) {
        coEvery { dao.updateProbeResultIfCurrent(any(), any(), any(), any(), any(), any()) } answers {
            writes.add(arg<Int>(3) to arg<String?>(4))
            if (writes.size <= failures) throw IOException("offline")
            1
        }
    }

    private suspend fun measure(service: SingboxProbeService, select: Boolean = false) {
        service.probeAndAutoSelect(
            listOf(profile),
            { id, active -> transitions += id to active },
            { completed += it },
            select,
        )
    }

    @Test
    fun unknownIdsAndLateStartsDoNotReopenCompletedRows() = runTest(dispatcher) {
        persistAfter(0)
        val success = SingboxProbeOutcome.Success(23)
        measure(
            service { start, finish ->
                start(99)
                finish(99, SingboxProbeOutcome.Success(1))
                start(profile.id)
                finish(profile.id, success)
                start(profile.id)
                mapOf(profile.id to success)
            },
        )
        assertEquals(listOf(profile.id to true, profile.id to false), transitions)
        assertEquals(listOf(profile.id), completed)
        assertEquals(listOf<Pair<Int, String?>>(23 to null), writes)
    }

    @Test
    fun transportFailureRetriesObservedResultWhenFirstCommitFailed() = runTest(dispatcher) {
        persistAfter(1)
        measure(
            service { start, finish ->
                start(profile.id)
                finish(profile.id, SingboxProbeOutcome.Success(21))
                throw IOException("transport closed")
            },
        )
        assertEquals(List<Pair<Int, String?>>(2) { 21 to null }, writes)
        assertEquals(listOf(profile.id), completed)
        assertEquals(listOf(profile.id to true, profile.id to false), transitions)
    }

    @Test
    fun missingOutcomeAndFailedWriteAreFinalizedOnceWithoutSelecting() = runTest(dispatcher) {
        persistAfter(1)
        measure(service { _, _ -> emptyMap() }, select = true)
        val failed = SingboxProbeService.LATENCY_FAILED to SingboxProbeService.PROBE_ERROR_FAILED
        assertEquals(List<Pair<Int, String?>>(2) { failed }, writes)
        assertEquals(listOf(profile.id), completed)
        coVerify(exactly = 0) { prefs.updateData(any()) }
    }

    @Test
    fun changedProtocolOrReplacedRowCannotBecomeManualSelection() = runTest(dispatcher) {
        persistAfter(0)
        val probe = service { _, _ -> mapOf(profile.id to SingboxProbeOutcome.Success(11)) }
        for (replacement in listOf(profile.copy(id = 100), profile.copy(protocolType = 3))) {
            coEvery { dao.getById(profile.id) } returns replacement
            measure(probe, select = true)
        }
        assertEquals(List(2) { profile.id }, completed)
        coVerify(exactly = 2) { dao.getById(profile.id) }
        coVerify(exactly = 0) { prefs.updateData(any()) }
    }

    @Test
    fun failedSelectionCommitPropagatesAndNextProbeRetriesIt() = runTest(dispatcher) {
        persistAfter(0)
        val probe = service { _, _ -> mapOf(profile.id to SingboxProbeOutcome.Success(10)) }
        coEvery { dao.getById(profile.id) } returns profile
        var committed = emptyPreferences()
        var attempts = 0
        coEvery { prefs.updateData(any()) } coAnswers {
            if (++attempts == 1) throw IOException("preferences unavailable")
            committed = firstArg<suspend (Preferences) -> Preferences>()(committed)
            committed
        }
        assertFailsWith<IOException> { measure(probe, select = true) }
        assertEquals(emptyPreferences(), committed)
        measure(probe, select = true)
        assertEquals(profile.id, committed[SingboxProbeService.SELECTED_PROFILE_KEY])
        assertEquals(List(2) { profile.id }, completed)
    }

    @Test
    fun repeatedCompletionCannotOverwriteCommittedLatency() = runTest(dispatcher) {
        persistAfter(0)
        measure(
            service { _, finish ->
                finish(profile.id, SingboxProbeOutcome.Success(23))
                finish(profile.id, SingboxProbeOutcome.Failure("late"))
                emptyMap()
            },
        )
        assertEquals(listOf<Pair<Int, String?>>(23 to null), writes)
        assertEquals(listOf(profile.id), completed)
    }

    @Test
    fun missingSummaryAfterFailedCommitRetriesFirstObservedLatency() = runTest(dispatcher) {
        persistAfter(1)
        measure(
            service { _, finish ->
                finish(profile.id, SingboxProbeOutcome.Success(17))
                finish(profile.id, SingboxProbeOutcome.Failure("late"))
                emptyMap()
            },
        )
        assertEquals(List<Pair<Int, String?>>(2) { 17 to null }, writes)
        assertEquals(listOf(profile.id), completed)
    }
}
