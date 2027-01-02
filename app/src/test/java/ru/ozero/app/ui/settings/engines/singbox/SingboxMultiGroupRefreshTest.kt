package ru.ozero.app.ui.settings.engines.singbox

import io.mockk.coEvery
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.singboxsubscription.SubscriptionRefreshErrorCode
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SingboxMultiGroupRefreshTest : SingboxSettingsViewModelTestFixture() {
    @Test
    fun `failure in one group does not end another group refresh`() = runTest {
        val first = group(1L, 0)
        val second = group(2L, 1)
        val harness = Harness(initialGroups = listOf(first, second))
        val releaseFirst = CompletableDeferred<Unit>()
        val releaseSecond = CompletableDeferred<Unit>()
        coEvery { harness.rawUpdater.refresh(first, false) } coAnswers {
            releaseFirst.await()
            Result.failure(IllegalStateException("offline"))
        }
        coEvery { harness.rawUpdater.refresh(second, false) } coAnswers {
            releaseSecond.await()
            Result.success(1)
        }
        harness.startStateCollection(backgroundScope)
        advanceUntilIdle()
        harness.viewModel.onRefresh()
        runCurrent()
        assertEquals(setOf(1L, 2L), harness.viewModel.state.value.isRefreshing)

        releaseFirst.complete(Unit)
        runCurrent()
        assertEquals(setOf(2L), harness.viewModel.state.value.isRefreshing)
        assertEquals(
            mapOf(1L to SubscriptionRefreshErrorCode.UNKNOWN),
            harness.viewModel.state.value.groupRefreshErrors,
        )

        releaseSecond.complete(Unit)
        runCurrent()
        assertTrue(harness.viewModel.state.value.isRefreshing.isEmpty())
        assertEquals(
            mapOf(1L to SubscriptionRefreshErrorCode.UNKNOWN),
            harness.viewModel.state.value.groupRefreshErrors,
        )
    }
}
