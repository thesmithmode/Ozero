package ru.ozero.app.ui.splittunnel

import android.database.sqlite.SQLiteDiskIOException
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteFullException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.corestorage.dao.AppSplitRuleDao
import ru.ozero.corestorage.entity.AppSplitRule
import ru.ozero.enginescore.settings.SplitTunnelMode
import kotlin.test.assertEquals
import kotlin.test.assertIs

@OptIn(ExperimentalCoroutinesApi::class)
internal class SplitTunnelRuleWriteRecoveryTest : SplitTunnelViewModelFixture() {
    @Test
    fun `failed app selection and removal preserve rules and can be retried`() = runTest {
        val existing = AppSplitRule("com.user.foo")
        val added = AppSplitRule("com.android.system")
        settings.setSplitMode(SplitTunnelMode.ALLOWLIST)
        dao.emit(listOf(existing))
        val failing = FailingRuleDao(dao)
        val vm = createViewModel(ruleDao = failing)
        advanceUntilIdle()

        failing.failure = SQLiteFullException("database full")
        vm.onToggleApp(added.packageName, true)
        advanceUntilIdle()
        assertEquals(listOf(existing), dao.flow.value)
        assertEquals(listOf(existing.packageName), selected(vm))
        vm.onToggleApp(added.packageName, true)
        advanceUntilIdle()
        assertEquals(setOf(existing, added), dao.flow.value.toSet())

        failing.failure = SQLiteDiskIOException("disk unavailable")
        vm.onToggleApp(added.packageName, false)
        advanceUntilIdle()
        assertEquals(setOf(existing, added), dao.flow.value.toSet())
        assertEquals(setOf(existing.packageName, added.packageName), selected(vm).toSet())
        vm.onToggleApp(added.packageName, false)
        advanceUntilIdle()
        assertEquals(listOf(existing), dao.flow.value)
        assertEquals(listOf(existing.packageName), selected(vm))
    }

    private fun selected(vm: SplitTunnelViewModel) =
        assertIs<SplitTunnelUiState.Content>(vm.uiState.value).apps.filter { it.included }.map { it.packageName }

    private class FailingRuleDao(private val stored: AppSplitRuleDao) : AppSplitRuleDao by stored {
        var failure: SQLiteException? = null
        override suspend fun upsert(rule: AppSplitRule) {
            failOnce()
            stored.upsert(rule)
        }
        override suspend fun delete(packageName: String) {
            failOnce()
            stored.delete(packageName)
        }
        private fun failOnce() {
            val pending = failure ?: return
            failure = null
            throw pending
        }
    }
}
