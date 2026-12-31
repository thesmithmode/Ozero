package ru.ozero.app.ui.settings.engines.singbox

import androidx.datastore.preferences.core.edit
import io.mockk.coEvery
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SingboxSettingsCountryFilterRecoveryTest : SingboxSettingsRecoveryFixture() {
    @Test
    fun failedCountryWriteReturnsFailureAndCanBeRetried() = runTest(dispatcher) {
        failCountryWrite = true
        val failed = vm.onSetExcludedCountries(group.id, setOf("FR"))
        advanceUntilIdle()
        assertFalse(failed.await())
        failCountryWrite = false
        val retry = vm.onSetExcludedCountries(group.id, setOf("FR"))
        advanceUntilIdle()
        assertTrue(retry.await())
        assertEquals(setOf("FR"), store.data.value[ru.ozero.enginesingbox.singboxExcludedCountriesKey(group.id)])
    }

    @Test
    fun failedCountryLookupReturnsFailureAndCanBeRetried() = runTest(dispatcher) {
        coEvery { groups.getById(group.id) } throws android.database.sqlite.SQLiteException("fixture")
        val failed = vm.onSetExcludedCountries(group.id, setOf("FR"))
        advanceUntilIdle()
        assertFalse(failed.await())
        assertNull(store.data.value[ru.ozero.enginesingbox.singboxExcludedCountriesKey(group.id)])
        coEvery { groups.getById(group.id) } returns group
        val retry = vm.onSetExcludedCountries(group.id, setOf("FR"))
        advanceUntilIdle()
        assertTrue(retry.await())
        assertEquals(setOf("FR"), store.data.value[ru.ozero.enginesingbox.singboxExcludedCountriesKey(group.id)])
    }

    @Test
    fun cancelledCountryLookupDoesNotReportFailure() = runTest(dispatcher) {
        coEvery { groups.getById(group.id) } throws kotlinx.coroutines.CancellationException("fixture")
        val result = vm.onSetExcludedCountries(group.id, setOf("FR"))
        advanceUntilIdle()
        kotlin.test.assertFailsWith<kotlinx.coroutines.CancellationException> { result.await() }
    }

    @Test
    fun applyingCountrySelectionReplacesTheEntireSet() = runTest(dispatcher) {
        val key = ru.ozero.enginesingbox.singboxExcludedCountriesKey(group.id)
        store.edit { it[key] = setOf("DE") }
        vm.onSetExcludedCountries(group.id, setOf("FR", "IT"))
        advanceUntilIdle()
        assertEquals(setOf("FR", "IT"), store.data.value[key])
    }
}
