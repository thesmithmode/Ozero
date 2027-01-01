package ru.ozero.app.ui.settings.engines.singbox

import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.mutablePreferencesOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginesingbox.SINGBOX_PINNED_PROFILE_KEY
import ru.ozero.singboxfmt.AbstractBean
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class SingboxProbeConcurrentPinTest : SingboxProbeServiceTestFixture() {
    @Test
    fun `pin added during probe preserves selected server while saving measured latency`() = runTest {
        val dao = FakeProxyProfileDao()
        val selected = makeProfile(1L, "selected.example", 443)
        val candidate = makeProfile(2L, "candidate.example", 443)
        val prefs = MutableStateFlow<Preferences>(
            mutablePreferencesOf(
                selectedProfileKey to selected.id,
                beanKey to selected.beanBlob,
            ),
        )
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val probe = object : SingboxProfileProbe {
            override suspend fun probeLatencyMs(bean: AbstractBean, settings: SingboxProfileProbeSettings): Int {
                started.complete(Unit)
                finish.await()
                return 10
            }
        }
        val job = launch { SingboxProbeService(dao, flowDataStore(prefs), probe).probeAndAutoSelect(listOf(candidate)) }
        started.await()
        prefs.value = prefs.value.toMutablePreferences().apply { this[SINGBOX_PINNED_PROFILE_KEY] = selected.id }
        finish.complete(Unit)
        job.join()

        assertEquals(10, dao.latencies[candidate.id])
        assertEquals(selected.id, prefs.value[selectedProfileKey])
        assertEquals(selected.id, prefs.value[SINGBOX_PINNED_PROFILE_KEY])
        assertContentEquals(selected.beanBlob, prefs.value[beanKey])
    }
}
