package ru.ozero.app.ui.strategy

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class StrategySettingsStoredBoundaryRecoveryTest {
    @Test
    fun invalidStoredNumbersAreBoundedOnReadAndPersistedOnlyAfterExplicitSave() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = context.getSharedPreferences("strategy-boundary-${UUID.randomUUID()}", Context.MODE_PRIVATE)
        assertTrue(
            prefs.edit()
                .putInt("byedpi_proxytest_requests_per_domain", 0)
                .putInt("byedpi_proxytest_concurrent_limit", 100)
                .putInt("byedpi_proxytest_timeout_seconds", 0)
                .putLong("byedpi_proxytest_delay_between_ms", 9000L)
                .putInt("byedpi_proxytest_evolution_population_size", 2)
                .putInt("byedpi_proxytest_evolution_elite_count", 10)
                .putFloat("byedpi_proxytest_evolution_mutation_rate", Float.NaN)
                .putFloat("byedpi_proxytest_evolution_target_fitness", Float.POSITIVE_INFINITY)
                .putString("unrelated", "keep")
                .commit(),
        )
        val before = prefs.all.toMap()
        val store = SharedPrefsStrategyTestSettingsStore(prefs)
        val loaded = store.load()
        assertEquals(1, loaded.requestsPerDomain)
        assertEquals(50, loaded.concurrentLimit)
        assertEquals(1, loaded.timeoutSeconds)
        assertEquals(5000L, loaded.delayBetweenMs)
        assertEquals(2, loaded.evolutionEliteCount)
        assertEquals(0.2f, loaded.evolutionMutationRate, 0f)
        assertEquals(0.85f, loaded.evolutionTargetFitness, 0f)
        assertEquals(before, prefs.all)

        store.save(loaded)
        assertEquals(loaded, SharedPrefsStrategyTestSettingsStore(prefs).loadForBackup())
        assertEquals(1, prefs.getInt("byedpi_proxytest_requests_per_domain", -1))
        assertEquals(2, prefs.getInt("byedpi_proxytest_evolution_elite_count", -1))
        assertEquals("keep", prefs.getString("unrelated", null))
    }
}
