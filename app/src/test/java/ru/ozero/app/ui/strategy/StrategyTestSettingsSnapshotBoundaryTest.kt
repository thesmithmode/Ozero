package ru.ozero.app.ui.strategy

import android.content.SharedPreferences
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.io.IOException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

internal class StrategyTestSettingsSnapshotBoundaryTest {
    @Test
    fun `nullable custom preference loads as empty text`() {
        val prefs = mockk<SharedPreferences>(relaxed = true)
        every { prefs.getString("byedpi_proxytest_custom_strategies", "") } returns null
        assertEquals("", SharedPrefsStrategyTestSettingsStore(prefs).load().customStrategies)
    }

    @Test
    fun `snapshot rejects an unsupported value and a non-string set`() {
        for (value in listOf(2.5, setOf(1))) {
            val prefs = mockk<SharedPreferences>()
            every { prefs.all } returns mutableMapOf(REQUESTS to value)
            val store = SharedPrefsStrategyTestSettingsStore(prefs)
            assertThrows(IOException::class.java) { store.loadForBackup() }
            assertThrows(IOException::class.java) { store.prepareBackupWrite { it } }
            verify(exactly = 0) { prefs.edit() }
        }
    }

    @Test
    fun `a typed snapshot cannot repair an unexplained class cast`() {
        for (values in listOf(emptyMap(), mapOf(REQUESTS to 3))) {
            val prefs = mockk<SharedPreferences>()
            every { prefs.all } returns values.toMutableMap()
            every { prefs.getInt(REQUESTS, 1) } throws ClassCastException("unexplained")
            val store = SharedPrefsStrategyTestSettingsStore(prefs)
            assertThrows(IOException::class.java) { store.prepareBackupWrite { it } }
            verify(exactly = 0) { prefs.edit() }
        }
    }

    @Test
    fun `successful commit with missing persisted values fails and can roll back`() {
        val prefs = mockk<SharedPreferences>(relaxed = true)
        val editor = mockk<SharedPreferences.Editor>(relaxed = true)
        every { prefs.all } returns mutableMapOf<String, Any>()
        every { prefs.edit() } returns editor
        every { editor.commit() } returns true
        val store = SharedPrefsStrategyTestSettingsStore(prefs)
        val prepared = store.prepareBackupWrite { it.copy(requestsPerDomain = 7) }

        assertThrows(IOException::class.java) { prepared.write() }
        prepared.rollback()
        assertEquals(emptyMap<String, Any>(), prefs.all)
        verify(exactly = 2) { editor.commit() }
    }

    private companion object {
        const val REQUESTS = "byedpi_proxytest_requests_per_domain"
    }
}
