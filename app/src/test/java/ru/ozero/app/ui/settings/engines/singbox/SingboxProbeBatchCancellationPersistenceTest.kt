package ru.ozero.app.ui.settings.engines.singbox

import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.mutablePreferencesOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.singboxfmt.AbstractBean
import kotlin.test.assertEquals

class SingboxProbeBatchCancellationPersistenceTest : SingboxProbeServiceTestFixture() {
    @Test
    fun cancellationPreservesCompletedResultAndFinalizesOnlyPendingProfile() = runTest {
        val dao = FakeProxyProfileDao()
        val first = makeProfile(701L, "first.example", 443)
        val second = makeProfile(702L, "second.example", 443)
        val prefs = MutableStateFlow<Preferences>(mutablePreferencesOf())
        val ready = CompletableDeferred<Unit>()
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
                onTargetStarted(first.id)
                onTargetStarted(second.id)
                onTargetCompleted(first.id, SingboxProbeOutcome.Success(18))
                ready.complete(Unit)
                awaitCancellation()
            }
        }
        val job = launch {
            SingboxProbeService(dao, flowDataStore(prefs), probe).probeAndAutoSelect(
                listOf(first, second),
                onProfileTestingChanged = { id, testing -> events += id to testing },
                onProfileCompleted = { completed += it },
            )
        }
        ready.await()
        job.cancelAndJoin()

        assertEquals(18, dao.latencies[first.id])
        assertEquals(null, dao.errors[first.id])
        assertEquals(SingboxProbeService.LATENCY_FAILED, dao.latencies[second.id])
        assertEquals(SingboxProbeService.PROBE_ERROR_CANCELLED, dao.errors[second.id])
        assertEquals(listOf(first.id to true, second.id to true, first.id to false, second.id to false), events)
        assertEquals(listOf(first.id, second.id), completed)
        assertEquals(emptyPreferences(), prefs.value)
    }
}
