package ru.ozero.app.ui.settings.engines.singbox

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.singboxroom.entity.SubscriptionGroup
import ru.ozero.singboxsubscription.SubscriptionRefreshErrorCode
import kotlin.test.assertEquals
import kotlin.test.assertNull

class InsecureSubscriptionRetryQueueBoundaryTest {
    private fun group(id: Long) = SubscriptionGroup(
        id = id, name = "Group $id", subscriptionUrl = "https://example.com/$id",
    )

    @Test
    fun unknownRefreshCannotRequestConsentOrDisplaceTheCurrentGroup() = runTest {
        val known = group(1)
        val unknown = group(2)
        val state = MutableStateFlow(SingboxSettingsUiState())
        val retries = mutableListOf<Long>()
        val retry = InsecureSubscriptionRetry(this, state) { retries.add(it) }
        val generation = retry.beginSecureRefresh(known.id)
        retry.updateInsecureRefreshEligibility(unknown, SubscriptionRefreshErrorCode.TLS_CERTIFICATE, generation)
        assertNull(state.value.pendingInsecureRefreshGroupId)
        retry.updateInsecureRefreshEligibility(known, SubscriptionRefreshErrorCode.TLS_CERTIFICATE, generation)
        retry.removeInsecureRefreshIfCurrent(unknown.id, generation)
        assertEquals(known.id, state.value.pendingInsecureRefreshGroupId)
        retry.confirm(true)
        advanceUntilIdle()
        assertEquals(listOf(known.id), retries)
        assertNull(state.value.pendingInsecureRefreshGroupId)
    }

    @Test
    fun staleTlsResultCannotRestoreAGroupRemovedFromTheMiddleOfTheQueue() = runTest {
        val first = group(1)
        val second = group(2)
        val third = group(3)
        val state = MutableStateFlow(SingboxSettingsUiState())
        val retries = mutableListOf<Long>()
        val retry = InsecureSubscriptionRetry(this, state) { retries.add(it) }
        val firstGeneration = retry.beginSecureRefresh(first.id)
        val oldSecondGeneration = retry.beginSecureRefresh(second.id)
        val thirdGeneration = retry.beginSecureRefresh(third.id)
        retry.updateInsecureRefreshEligibility(first, SubscriptionRefreshErrorCode.TLS_CERTIFICATE, firstGeneration)
        retry.updateInsecureRefreshEligibility(
            second, SubscriptionRefreshErrorCode.TLS_CERTIFICATE, oldSecondGeneration,
        )
        retry.updateInsecureRefreshEligibility(third, SubscriptionRefreshErrorCode.TLS_CERTIFICATE, thirdGeneration)

        val newSecondGeneration = retry.beginSecureRefresh(second.id)
        retry.updateInsecureRefreshEligibility(
            second, SubscriptionRefreshErrorCode.TLS_CERTIFICATE, oldSecondGeneration,
        )
        retry.removeInsecureRefreshIfCurrent(second.id, oldSecondGeneration)
        assertEquals(first.id, state.value.pendingInsecureRefreshGroupId)
        retry.confirm(false)
        assertEquals(third.id, state.value.pendingInsecureRefreshGroupId)
        retry.confirm(true)
        advanceUntilIdle()
        assertEquals(listOf(third.id), retries)
        assertNull(state.value.pendingInsecureRefreshGroupId)

        retry.updateInsecureRefreshEligibility(
            second, SubscriptionRefreshErrorCode.TLS_CERTIFICATE, newSecondGeneration,
        )
        assertEquals(second.id, state.value.pendingInsecureRefreshGroupId)
        retry.confirm(true)
        advanceUntilIdle()
        assertEquals(listOf(third.id, second.id), retries)
        assertNull(state.value.pendingInsecureRefreshGroupId)
    }
}
