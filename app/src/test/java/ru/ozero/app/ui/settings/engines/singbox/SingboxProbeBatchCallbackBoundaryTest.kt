package ru.ozero.app.ui.settings.engines.singbox

import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.mutablePreferencesOf
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.singboxfmt.AbstractBean
import kotlin.test.assertEquals

class SingboxProbeBatchCallbackBoundaryTest : SingboxProbeServiceTestFixture() {
    @Test
    fun `duplicate and unknown batch callbacks cannot overwrite a completed result`() = runTest {
        val prefs = MutableStateFlow<Preferences>(mutablePreferencesOf())
        val dao = FakeProxyProfileDao()
        val profile = makeProfile(41L, "probe.example", 443)
        val events = mutableListOf<Pair<Long, Boolean>>()
        val completed = mutableListOf<Long>()
        val probe = object : SingboxProfileProbe, SingboxBatchProfileProbe {
            override suspend fun probeLatencyMs(bean: AbstractBean, settings: SingboxProfileProbeSettings): Int = 0

            override suspend fun probeBatch(
                targets: List<SingboxProfileProbeTarget>,
                settings: SingboxProfileProbeSettings,
                onTargetStarted: (Long) -> Unit,
                onTargetCompleted: suspend (Long, SingboxProbeOutcome) -> Unit,
            ): Map<Long, SingboxProbeOutcome> {
                val id = targets.single().profileId
                onTargetStarted(999L)
                onTargetCompleted(999L, SingboxProbeOutcome.Success(1))
                onTargetStarted(id)
                onTargetCompleted(id, SingboxProbeOutcome.Success(18))
                onTargetCompleted(id, SingboxProbeOutcome.Success(2))
                onTargetStarted(id)
                return mapOf(id to SingboxProbeOutcome.Success(3))
            }
        }

        SingboxProbeService(dao, flowDataStore(prefs), probe).probeAndAutoSelect(
            listOf(profile),
            onProfileTestingChanged = { id, testing -> events += id to testing },
            onProfileCompleted = { completed += it },
        )

        assertEquals(mapOf(profile.id to 18), dao.latencies)
        assertEquals(listOf(profile.id to true, profile.id to false), events)
        assertEquals(listOf(profile.id), completed)
        assertEquals(profile.id, prefs.value[selectedProfileKey])
    }
}
