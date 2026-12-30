package ru.ozero.app.ui.settings.engines.singbox

import io.mockk.coEvery
import io.mockk.coVerify
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.singboxsubscription.SubscriptionRefreshErrorCode
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class SingboxRefreshErrorPrivacyTest : SingboxSettingsViewModelTestFixture() {
    @Test
    fun `refresh errors do not retain subscription credentials in state`() = runTest {
        val subscription = group(id = 1L, userOrder = 0).copy(subscriptionUrl = "https://account.example/subscription")
        val harness = Harness(initialGroups = listOf(subscription))
        val sensitive = "https://account.example/private-path?token=synthetic-key"
        harness.startStateCollection(backgroundScope)
        advanceUntilIdle()

        coEvery { harness.rawUpdater.refresh(any()) } returns Result.failure(IllegalStateException(sensitive))
        harness.viewModel.onRefresh(1L)
        advanceUntilIdle()
        val resultError = assertNotNull(harness.viewModel.state.value.groupRefreshErrors[1L])
        assertEquals(SubscriptionRefreshErrorCode.UNKNOWN, resultError)
        assertFalse(resultError.contains(sensitive))
        assertFalse(resultError.contains("synthetic-key"))

        coEvery { harness.rawUpdater.refresh(any()) } throws IllegalStateException(sensitive)
        harness.viewModel.onRefresh(1L)
        advanceUntilIdle()
        val thrownError = assertNotNull(harness.viewModel.state.value.groupRefreshErrors[1L])
        assertEquals(SubscriptionRefreshErrorCode.UNKNOWN, thrownError)
        assertFalse(thrownError.contains(sensitive))
        assertFalse(thrownError.contains("synthetic-key"))
    }

    @Test
    fun `legacy stored error cannot expose credentials or trigger TLS retry`() = runTest {
        val sensitive = "https://account.example/private-path?token=synthetic-key"
        val storedGroup = group(id = 1L, userOrder = 0).copy(
            subscriptionUrl = "https://account.example/subscription",
            lastRefreshErrorCode = sensitive,
        )
        val harness = Harness(initialGroups = listOf(storedGroup))
        harness.startStateCollection(backgroundScope)
        advanceUntilIdle()
        val safeGroup = storedGroup.copy(lastRefreshErrorCode = SubscriptionRefreshErrorCode.UNKNOWN)
        assertEquals(safeGroup, harness.viewModel.state.value.groups.single())
        assertEquals(storedGroup, harness.groupsFlow.value.single())
        coEvery { harness.rawUpdater.refresh(any()) } returns
            Result.failure(IllegalStateException(SubscriptionRefreshErrorCode.TLS_CERTIFICATE))

        harness.viewModel.onRefresh(1L)
        advanceUntilIdle()

        assertEquals(SubscriptionRefreshErrorCode.UNKNOWN, harness.viewModel.state.value.groupRefreshErrors[1L])
        assertNull(harness.viewModel.state.value.pendingInsecureRefreshGroupId)
        assertEquals(safeGroup, harness.viewModel.state.value.groups.single())
        assertEquals(storedGroup, harness.groupsFlow.value.single())
        coVerify(exactly = 1) { harness.rawUpdater.refresh(storedGroup) }
    }

    @Test
    fun `known refresh codes remain available for returned and thrown failures`() = runTest {
        val subscription = group(id = 1L, userOrder = 0).copy(subscriptionUrl = "https://account.example/subscription")
        val harness = Harness(initialGroups = listOf(subscription))
        harness.startStateCollection(backgroundScope)
        advanceUntilIdle()
        val codes = listOf(
            SubscriptionRefreshErrorCode.TLS_CERTIFICATE,
            SubscriptionRefreshErrorCode.TIMEOUT,
            SubscriptionRefreshErrorCode.DNS,
            SubscriptionRefreshErrorCode.HTTP,
            SubscriptionRefreshErrorCode.NO_PROFILES,
            SubscriptionRefreshErrorCode.BODY_TOO_LARGE,
            SubscriptionRefreshErrorCode.INVALID_URL,
            SubscriptionRefreshErrorCode.NETWORK,
            SubscriptionRefreshErrorCode.UNKNOWN,
        )
        for (code in codes) {
            coEvery { harness.rawUpdater.refresh(any()) } returns Result.failure(IllegalStateException(code))
            harness.viewModel.onRefresh(1L)
            advanceUntilIdle()
            assertEquals(code, harness.viewModel.state.value.groupRefreshErrors[1L])

            coEvery { harness.rawUpdater.refresh(any()) } throws IllegalStateException(code)
            harness.viewModel.onRefresh(1L)
            advanceUntilIdle()
            assertEquals(code, harness.viewModel.state.value.groupRefreshErrors[1L])
        }
    }
}
