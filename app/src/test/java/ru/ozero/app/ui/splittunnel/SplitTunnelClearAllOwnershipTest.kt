package ru.ozero.app.ui.splittunnel

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.corestorage.dao.AppSplitRuleDao
import ru.ozero.corestorage.entity.AppSplitRule
import ru.ozero.enginescore.settings.SplitTunnelMode
import ru.ozero.enginescore.EngineId
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
internal class SplitTunnelClearAllOwnershipTest : SplitTunnelViewModelFixture() {
    @Test
    fun clearingAnOldListDoesNotDeleteRulesFromTheNewMode() = runTest {
        val both = listOf(AppSplitRule("com.user.foo"), AppSplitRule("com.user.bar", isExcluded = true))
        dao.emit(both)
        settings.setSplitMode(SplitTunnelMode.ALLOWLIST)
        advanceUntilIdle()
        val displayed = viewModel.uiState.value as SplitTunnelUiState.Content
        assertEquals(SplitTunnelMode.ALLOWLIST, displayed.mode)
        assertEquals(1, displayed.selectedCount)
        viewModel.onClearAll()
        settings.setSplitMode(SplitTunnelMode.BLOCKLIST)
        advanceUntilIdle()
        assertEquals(both, dao.flow.value)

        viewModel.onClearAll()
        advanceUntilIdle()
        assertEquals(both.take(1), dao.flow.value)
    }

    @Test
    fun `clear does not delete when tunnel starts during snapshot`() = runTest {
        val rule = AppSplitRule("com.user.foo")
        dao.emit(listOf(rule))
        settings.setSplitMode(SplitTunnelMode.ALLOWLIST)
        val gated = SnapshotDao(dao)
        val vm = createViewModel(apps, gated)
        advanceUntilIdle()
        vm.onClearAll()
        advanceUntilIdle()
        assertTrue(gated.entered.isCompleted)
        tunnelController.onProbing(EngineId.WARP)
        gated.release.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf(rule), dao.flow.value)
    }

    @Test
    fun `clear write failure leaves rules intact without crashing scope`() = runTest {
        val rule = AppSplitRule("com.user.foo")
        dao.emit(listOf(rule))
        settings.setSplitMode(SplitTunnelMode.ALLOWLIST)
        val gated = SnapshotDao(dao, failWrite = true)
        val vm = createViewModel(apps, gated)
        advanceUntilIdle()
        vm.onClearAll()
        advanceUntilIdle()
        gated.release.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf(rule), dao.flow.value)
    }

    @Test
    fun `clear all preserves new rules and a snapshot rule moved to the other mode`() = runTest {
        val gatedDao = GatedClearDao(dao)
        dao.emit(
            listOf(AppSplitRule("com.user.foo"), AppSplitRule("com.user.bar"), AppSplitRule("opposite", true)),
        )
        settings.setSplitMode(SplitTunnelMode.ALLOWLIST)
        val vm = createViewModel(apps, gatedDao)
        advanceUntilIdle()
        vm.onClearAll()
        advanceUntilIdle()
        assertTrue(gatedDao.entered.isCompleted)
        try {
            vm.onToggleApp("later-same-mode", true)
            vm.onToggleApp("com.user.foo", true)
            advanceUntilIdle()
            vm.onModeChange(SplitTunnelMode.BLOCKLIST)
            advanceUntilIdle()
            vm.onToggleApp("com.user.bar", true)
            advanceUntilIdle()
        } finally {
            gatedDao.release.complete(Unit)
        }
        advanceUntilIdle()
        assertEquals(
            setOf(
                AppSplitRule("com.user.bar", true), AppSplitRule("com.user.foo"),
                AppSplitRule("opposite", true), AppSplitRule("later-same-mode"),
            ),
            dao.flow.value.toSet(),
        )
    }

    private class GatedClearDao(private val delegate: AppSplitRuleDao) : AppSplitRuleDao by delegate {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        private val writes = Mutex()

        override suspend fun upsert(rule: AppSplitRule) = writes.withLock { delegate.upsert(rule) }
        override suspend fun delete(packageName: String) = writes.withLock { delegate.delete(packageName) }

        override suspend fun clearModeSnapshot(isExcluded: Boolean, canDelete: () -> Boolean) = writes.withLock {
            entered.complete(Unit)
            release.await()
            delegate.clearModeSnapshot(isExcluded, canDelete)
        }
    }

    private class SnapshotDao(
        private val delegate: AppSplitRuleDao,
        private val failWrite: Boolean = false,
    ) : AppSplitRuleDao by delegate {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()

        override suspend fun clearModeSnapshot(isExcluded: Boolean, canDelete: () -> Boolean) {
            val selected = delegate.getForMode(isExcluded).map { it.packageName }
            entered.complete(Unit)
            release.await()
            if (!canDelete()) return
            if (failWrite) throw IllegalStateException("write failed")
            delegate.deleteModeSnapshot(isExcluded, selected)
        }
    }
}
