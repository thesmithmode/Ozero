package ru.ozero.app.di

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import ru.ozero.app.ui.settings.engines.singbox.SingboxProbeService
import ru.ozero.enginesingbox.SINGBOX_AUTO_GROUP_KEY
import ru.ozero.enginesingbox.SINGBOX_PINNED_PROFILE_KEY
import ru.ozero.enginesingbox.SINGBOX_PIN_IDENTITY_KEY
import ru.ozero.enginesingbox.singboxExcludedCountriesKey
import ru.ozero.singboxfmt.BuiltinSubscriptionPolicy
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SingboxRecoveryPartialJournalTest {
    @Test fun missingPolicyJournalDoesNotOverwriteStagedPolicyOrBlockSelectionRecovery() {
        val old = RestoredAutoPolicy(1L, 3L, mapOf(1L to setOf("US")), "old")
        val staged = RestoredAutoPolicy(2L, 4L, mapOf(2L to setOf("DE")), "new")
        for (missing in listOf("old", "new")) {
            val values = mutablePreferencesOf()
            old.write(values)
            RestoredSelection(3L, byteArrayOf(1)).write(values)
            SingboxRestoreRecovery.stage(values, "token", RestoredSelection(4L, byteArrayOf(2)), staged)
            values.remove(stringPreferencesKey("restore.pending.$missing.policy"))

            SingboxRestoreRecovery.finish(values, "token", false)

            assertEquals(3L, values[SingboxProbeService.SELECTED_PROFILE_KEY])
            assertContentEquals(byteArrayOf(1), values[SingboxProbeService.BEAN_KEY])
            assertEquals(staged, RestoredAutoPolicy.read(values))
            assertFalse(values.asMap().keys.any { it.name.startsWith("restore.pending.") })
        }
    }

    @Test fun malformedExcludedCountryEntriesDoNotHideValidPolicy() {
        val values = mutablePreferencesOf(
            SINGBOX_AUTO_GROUP_KEY to 4L,
            SINGBOX_PINNED_PROFILE_KEY to 8L,
            SINGBOX_PIN_IDENTITY_KEY to "pin",
            singboxExcludedCountriesKey(4L) to setOf("DE", "US"),
            stringPreferencesKey("singbox_auto_excluded_countries_7") to "FR",
            stringSetPreferencesKey("singbox_auto_excluded_countries_invalid") to setOf("CA"),
            stringSetPreferencesKey("unrelated_9") to setOf("GB"),
        )
        assertEquals(
            RestoredAutoPolicy(4L, 8L, mapOf(4L to setOf("DE", "US")), "pin"),
            RestoredAutoPolicy.read(values),
        )
    }

    @Test fun cancelledHistoryWritePreservesEarlierEntriesAndRetryAddsTheNewOne() = runBlocking {
        val urls = listOf("https://first.example/sub", "https://second.example/sub")
        val store = CancelOnceStore()
        val history = SingboxPresetSeedHistory(store) { urls }
        val first = requireNotNull(BuiltinSubscriptionPolicy.key(urls[0], urls))
        val second = requireNotNull(BuiltinSubscriptionPolicy.key(urls[1], urls))
        history.remember(first)
        store.cancelNext = true
        assertFailsWith<CancellationException> { history.remember(second) }
        val key = stringSetPreferencesKey("builtin_subscription_seed_history")
        assertEquals(setOf(first), store.data.first()[key])
        history.remember(second)
        assertEquals(setOf(first, second), history.keys())
    }

    private class CancelOnceStore : DataStore<Preferences> {
        private val state = MutableStateFlow<Preferences>(emptyPreferences())
        var cancelNext = false
        override val data: Flow<Preferences> get() = state
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
            val next = transform(state.value)
            if (cancelNext) {
                cancelNext = false
                throw CancellationException("cancelled before commit")
            }
            state.value = next
            return next
        }
    }
}
