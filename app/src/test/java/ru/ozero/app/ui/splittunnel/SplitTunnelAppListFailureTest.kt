package ru.ozero.app.ui.splittunnel

import android.os.DeadObjectException
import android.os.TransactionTooLargeException
import androidx.compose.ui.graphics.ImageBitmap
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.corestorage.entity.AppSplitRule
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
internal class SplitTunnelAppListFailureTest : SplitTunnelViewModelFixture() {
    @Test
    fun `partial list is displayed and retried once to recover a profile`() = runTest {
        val provider = PartialProvider(sample.take(1), sample)
        val vm = createViewModel(provider)
        runCurrent()
        assertEquals(sample.take(1), vm.routingApps.value)
        assertEquals(1, provider.reads)
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(sample, vm.routingApps.value)
        assertEquals(2, provider.reads)
    }

    @Test
    fun `persistent partial list gets only one automatic retry`() = runTest {
        val provider = PartialProvider(sample.take(1), sample.take(1), alwaysPartial = true)
        val vm = createViewModel(provider)
        runCurrent()
        advanceTimeBy(120_000)
        runCurrent()
        assertEquals(2, provider.reads)
        assertEquals(sample.take(1), vm.routingApps.value)
    }

    @Test
    fun `new refresh cancels partial retry and retains newer data`() = runTest {
        val provider = PartialProvider(sample.take(1), sample)
        val vm = createViewModel(provider)
        runCurrent()
        vm.refreshApps()
        runCurrent()
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(2, provider.reads)
        assertEquals(sample, vm.routingApps.value)
    }

    @Test
    fun `leaving cancels partial retry`() = runTest {
        val provider = PartialProvider(sample.take(1), sample)
        val vm = createViewModel(provider)
        runCurrent()
        vm.viewModelScope.cancel()
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(1, provider.reads)
    }

    @Test
    fun `initial repeated binder failures retry in background with increasing delays`() = runTest {
        val provider = FailingProvider(sample, failures = 3)
        val vm = createViewModel(provider)
        runCurrent()
        assertEquals(2, provider.reads)
        assertIs<SplitTunnelUiState.Loading>(vm.uiState.value)

        advanceTimeBy(4_999)
        runCurrent()
        assertEquals(2, provider.reads)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(3, provider.reads)
        assertIs<SplitTunnelUiState.Loading>(vm.uiState.value)

        advanceTimeBy(9_999)
        runCurrent()
        assertEquals(3, provider.reads)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(4, provider.reads)
        assertEquals(sample, vm.routingApps.value)
        assertIs<SplitTunnelUiState.Content>(vm.uiState.value)
    }

    @Test
    fun `new refresh cancels pending background retry`() = runTest {
        val provider = FailingProvider(sample, failures = 2)
        val vm = createViewModel(provider)
        runCurrent()
        assertEquals(2, provider.reads)

        vm.refreshApps()
        runCurrent()
        assertEquals(3, provider.reads)
        assertIs<SplitTunnelUiState.Content>(vm.uiState.value)
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(3, provider.reads)
    }

    @Test
    fun `initial transient binder failure retries without presenting empty content`() = runTest {
        val provider = FailingProvider(sample, failures = 1)
        val vm = createViewModel(provider)
        advanceUntilIdle()
        assertEquals(2, provider.reads)
        assertEquals(sample, vm.routingApps.value)
        assertIs<SplitTunnelUiState.Content>(vm.uiState.value)
    }

    @Test
    fun `failed refresh preserves existing content until background retry succeeds`() = runTest {
        val provider = FailingProvider(sample)
        val vm = createViewModel(provider)
        advanceUntilIdle()
        vm.onQuery("foo")
        dao.emit(listOf(AppSplitRule("com.user.foo", isExcluded = false)))
        advanceUntilIdle()
        val before = assertIs<SplitTunnelUiState.Content>(vm.uiState.value)
        assertTrue(before.apps.single().included)
        val updated = sample.map { if (it.packageName == "com.user.foo") it.copy(label = "foo updated") else it }
        provider.apps = updated
        provider.failures = 2
        vm.refreshApps()
        runCurrent()
        assertEquals(before, vm.uiState.value)
        assertEquals(sample, vm.routingApps.value)
        assertEquals(3, provider.reads)
        advanceTimeBy(4_999)
        runCurrent()
        assertEquals(before, vm.uiState.value)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(updated, vm.routingApps.value)
        val after = assertIs<SplitTunnelUiState.Content>(vm.uiState.value)
        assertTrue(after.apps.single().included)
        assertEquals(4, provider.reads)
    }

    @Test
    fun `new refresh cancels pending retry after failed refresh`() = runTest {
        val provider = FailingProvider(sample)
        val vm = createViewModel(provider)
        runCurrent()
        provider.failures = 2
        vm.refreshApps()
        runCurrent()
        assertEquals(3, provider.reads)
        assertEquals(sample, vm.routingApps.value)

        vm.refreshApps()
        runCurrent()
        assertEquals(4, provider.reads)
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(4, provider.reads)
    }

    @Test
    fun `cancelled app read is not retried`() = runTest {
        var reads = 0
        var readJob: Job? = null
        val provider = object : AppListProvider {
            override val packageChanges = emptyFlow<Unit>()
            override suspend fun loadApps(): List<InstalledApp> {
                reads++
                readJob = currentCoroutineContext()[Job]
                throw CancellationException("cancelled")
            }
            override suspend fun refreshApps(): List<InstalledApp> = loadApps()
            override suspend fun loadIcon(packageName: String): ImageBitmap? = null
        }
        val vm = createViewModel(provider)
        runCurrent()
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(1, reads)
        assertTrue(requireNotNull(readJob).isCancelled)
        assertIs<SplitTunnelUiState.Loading>(vm.uiState.value)
    }

    @Test
    fun `binder classifier handles coroutine copies without swallowing cancellation or dead binder`() {
        val failure = RuntimeException(TransactionTooLargeException("fixture"))
        assertTrue(failure.isRecoverableAppListFailure())
        assertTrue(RuntimeException(failure.message, failure).isRecoverableAppListFailure())
        assertFalse(RuntimeException(DeadObjectException()).isRecoverableAppListFailure())
        assertFalse(RuntimeException("outer", RuntimeException("different", failure)).isRecoverableAppListFailure())
        assertFalse(CancellationException("cancelled").isRecoverableAppListFailure())
    }

    private class PartialProvider(
        private val partial: List<InstalledApp>,
        private val recovered: List<InstalledApp>,
        private val alwaysPartial: Boolean = false,
    ) : AppListProvider {
        override val packageChanges = emptyFlow<Unit>()
        var reads = 0
        override suspend fun loadApps(): List<InstalledApp> = error("use snapshot")
        override suspend fun refreshApps(): List<InstalledApp> = error("use snapshot")
        override suspend fun loadIcon(packageName: String): ImageBitmap? = null
        override suspend fun loadAppsSnapshot(refresh: Boolean): AppListSnapshot {
            reads++
            return if (reads == 1 || alwaysPartial) {
                AppListSnapshot(partial, complete = false)
            } else {
                AppListSnapshot(recovered, complete = true)
            }
        }
    }

    private class FailingProvider(var apps: List<InstalledApp>, var failures: Int = 0) : AppListProvider {
        override val packageChanges = emptyFlow<Unit>()
        var reads = 0
        override suspend fun loadApps(): List<InstalledApp> = read()
        override suspend fun refreshApps(): List<InstalledApp> = read()
        override suspend fun loadIcon(packageName: String): ImageBitmap? = null
        private fun read(): List<InstalledApp> {
            reads++
            if (failures > 0) {
                failures--
                throw IllegalStateException(TransactionTooLargeException("fixture"))
            }
            return apps
        }
    }
}
