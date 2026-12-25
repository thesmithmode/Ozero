package ru.ozero.app.di

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.app.ui.strategy.SharedPrefsStrategyTestSettingsStore
import ru.ozero.app.ui.strategy.StrategyTestSettings
import java.io.IOException

internal class StrategyBackupSettingsOwnershipTest {
    @Test
    fun `same-model interactive save retires an already prepared ownership epoch`() {
        val (preferences, store) = fixture()
        val before = preferences.copyValues()

        val prepared = store.prepareBackupWrite { it.copy(requestsPerDomain = 7) }
        store.save(store.load())
        assertEquals(before, preferences.copyValues())

        assertThrows(IOException::class.java) { prepared.write() }
        prepared.rollback()
        assertEquals(0, preferences.commitCalls)
        assertEquals(before, preferences.copyValues())
        assertFreshRetry(preferences, store)
    }

    @Test
    fun `raw owned preference edit before apply rejects the stale snapshot`() {
        val (preferences, store) = fixture()

        val prepared = store.prepareBackupWrite { it.copy(requestsPerDomain = 7) }
        preferences.proxy.edit().putInt(REQUESTS, 9).apply()
        val newer = preferences.copyValues()

        assertThrows(IOException::class.java) { prepared.write() }
        prepared.rollback()
        assertEquals(0, preferences.commitCalls)
        assertEquals(newer, preferences.copyValues())
        assertEquals(9, store.load().requestsPerDomain)
        assertFreshRetry(preferences, store)
    }

    @Test
    fun `successful commit receipt cannot hide a newer raw owned preference edit`() {
        val (preferences, store) = fixture()
        val prepared = store.prepareBackupWrite { it.copy(requestsPerDomain = 7) }
        var newer: Map<String, Any>? = null
        // The existing double applies the committed map before this callback and
        // then returns true. A separate editor really changes the underlying map.
        preferences.afterCommit = { call ->
            if (call == 1) {
                assertEquals(7, store.load().requestsPerDomain)
                preferences.proxy.edit().putInt(REQUESTS, 11).apply()
                newer = preferences.copyValues()
            }
        }

        assertThrows(IOException::class.java) { prepared.write() }
        assertEquals(1, preferences.commitCalls)
        assertEquals(checkNotNull(newer), preferences.copyValues())
        assertThrows(IOException::class.java) { prepared.rollback() }
        assertEquals(newer, preferences.copyValues())
        assertEquals(1, preferences.commitCalls)
        assertEquals(11, store.load().requestsPerDomain)
    }

    @Test
    fun `raw owned preference edit after apply prevents rollback from overwriting it`() {
        val (preferences, store) = fixture()
        val prepared = store.prepareBackupWrite { it.copy(requestsPerDomain = 7) }
        prepared.write()
        assertEquals(1, preferences.commitCalls)
        assertEquals(7, store.load().requestsPerDomain)

        preferences.proxy.edit().putInt(REQUESTS, 9).apply()
        val newer = preferences.copyValues()
        assertThrows(IOException::class.java) { prepared.rollback() }
        assertEquals(1, preferences.commitCalls)
        assertEquals(newer, preferences.copyValues())
        assertEquals(9, store.load().requestsPerDomain)
    }

    private fun assertFreshRetry(
        preferences: StrategyBackupPreferencesDouble,
        store: SharedPrefsStrategyTestSettingsStore,
    ) {
        val before = preferences.copyValues()
        val retry = store.prepareBackupWrite { it.copy(requestsPerDomain = 7) }
        retry.write()
        assertEquals(7, store.load().requestsPerDomain)
        retry.rollback()
        assertEquals(before, preferences.copyValues())
        assertEquals(2, preferences.commitCalls)
    }

    private fun fixture(): Pair<StrategyBackupPreferencesDouble, SharedPrefsStrategyTestSettingsStore> {
        val preferences = StrategyBackupPreferencesDouble(mapOf("unrelated" to "keep"))
        val store = SharedPrefsStrategyTestSettingsStore(preferences.proxy)
        // Seed every owned key, so the same-model write really changes the epoch
        // without also changing the raw map or adding previously absent defaults.
        store.save(StrategyTestSettings(requestsPerDomain = 2))
        return preferences to store
    }

    private companion object {
        const val REQUESTS = "byedpi_proxytest_requests_per_domain"
    }
}
