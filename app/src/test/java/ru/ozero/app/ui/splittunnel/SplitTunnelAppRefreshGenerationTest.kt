package ru.ozero.app.ui.splittunnel

import android.os.TransactionTooLargeException
import androidx.compose.ui.graphics.ImageBitmap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
internal class SplitTunnelAppRefreshGenerationTest : SplitTunnelViewModelFixture() {
    @Test
    fun `late binder failure cannot restart a superseded initial read`() = runTest {
        val slow = CompletableDeferred<AppListSnapshot>()
        val provider = ScriptedProvider {
            when (it) {
                1 -> slow.await()
                2 -> AppListSnapshot(sample, complete = true)
                else -> error("stale read retried")
            }
        }
        val vm = createViewModel(provider)
        runCurrent()
        vm.refreshApps()
        runCurrent()
        assertEquals(sample, vm.routingApps.value)
        slow.completeExceptionally(binderFailure())
        runCurrent()
        advanceTimeBy(60_001)
        runCurrent()
        assertEquals(listOf(false, true), provider.requests)
        assertEquals(sample, vm.routingApps.value)
    }

    @Test
    fun `late incomplete response cannot replace a full refresh or schedule another read`() = runTest {
        val slow = CompletableDeferred<AppListSnapshot>()
        val provider = ScriptedProvider {
            if (it == 1) slow.await() else AppListSnapshot(sample, complete = true)
        }
        val vm = createViewModel(provider)
        runCurrent()
        vm.refreshApps()
        runCurrent()
        slow.complete(AppListSnapshot(sample.take(1), complete = false))
        runCurrent()
        assertEquals(sample, vm.routingApps.value)
        advanceTimeBy(5_001)
        runCurrent()
        assertEquals(listOf(false, true), provider.requests)
        assertEquals(sample, vm.routingApps.value)
    }

    @Test
    fun `binder backoff caps at a minute and manual refresh starts with a fresh budget`() = runTest {
        val provider = ScriptedProvider {
            when (it) {
                8 -> AppListSnapshot(sample.take(1), complete = true)
                11 -> AppListSnapshot(sample, complete = true)
                else -> throw binderFailure()
            }
        }
        val vm = createViewModel(provider)
        runCurrent()
        assertEquals(2, provider.requests.size)
        listOf(5_000L, 10_000L, 20_000L, 40_000L, 60_000L, 60_000L).forEachIndexed { index, delay ->
            advanceTimeBy(delay)
            assertEquals(2 + index, provider.requests.size)
            runCurrent()
            assertEquals(3 + index, provider.requests.size)
        }
        assertEquals(sample.take(1), vm.routingApps.value)
        vm.refreshApps()
        runCurrent()
        advanceTimeBy(5_000)
        assertEquals(10, provider.requests.size)
        assertEquals(sample.take(1), vm.routingApps.value)
        runCurrent()
        assertEquals(sample, vm.routingApps.value)
        assertEquals(List(8) { false } + List(3) { true }, provider.requests)
    }

    @Test
    fun `partial snapshot remains usable while its recovery hits a binder outage`() = runTest {
        val provider = ScriptedProvider {
            when (it) {
                1 -> AppListSnapshot(sample.take(1), complete = false)
                2, 3 -> throw binderFailure()
                4 -> AppListSnapshot(sample, complete = true)
                else -> error("retry after recovery")
            }
        }
        val vm = createViewModel(provider)
        runCurrent()
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(3, provider.requests.size)
        assertEquals(sample.take(1), vm.routingApps.value)
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(sample, vm.routingApps.value)
        advanceTimeBy(60_001)
        assertEquals(List(4) { false }, provider.requests)
    }

    @Test
    fun `copied binder failures retain size classification but unrelated wrappers do not`() {
        val failure = binderFailure()
        val copy = RuntimeException(failure)
        assertTrue(copy.isOversizedAppListFailure())
        assertTrue(copy.isRecoverableAppListFailure())
        val differentType = IllegalStateException(failure.message, failure)
        assertFalse(differentType.isOversizedAppListFailure())
        assertFalse(differentType.isRecoverableAppListFailure())
        val differentMessage = RuntimeException("app configuration failed", failure)
        assertFalse(differentMessage.isRecoverableAppListFailure())
        assertFalse(differentMessage.isOversizedAppListFailure())
    }

    private fun binderFailure() = RuntimeException(TransactionTooLargeException("snapshot"))

    private class ScriptedProvider(private val read: suspend (Int) -> AppListSnapshot) : AppListProvider {
        override val packageChanges = emptyFlow<Unit>()
        val requests = mutableListOf<Boolean>()

        override suspend fun loadApps(): List<InstalledApp> = error("snapshot required")
        override suspend fun refreshApps(): List<InstalledApp> = error("snapshot required")
        override suspend fun loadIcon(packageName: String): ImageBitmap? = null
        override suspend fun loadAppsSnapshot(refresh: Boolean): AppListSnapshot {
            requests += refresh
            return read(requests.size)
        }
    }
}
