package ru.ozero.app.ui.settings.engines.singbox

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.singboxroom.entity.SubscriptionGroup
import ru.ozero.singboxsubscription.SubscriptionRefreshErrorCode
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class InsecureSubscriptionRetryQueueBoundaryTest {
    private fun group(id: Long) = SubscriptionGroup(
        id = id, name = "Group $id", subscriptionUrl = "https://example.com/$id",
    )

    @Test
    fun earlierResultWhileNewerRefreshRunsPreservesNewerTlsConsent() = runTest {
        val group = group(1)
        val state = MutableStateFlow(SingboxSettingsUiState())
        val retries = mutableListOf<Long>()
        val retry = InsecureSubscriptionRetry(this, state) { retries.add(it) }
        val oldGeneration = retry.beginSecureRefresh(group.id)
        val newGeneration = retry.beginSecureRefresh(group.id)

        retry.recordSecureResult(group.id, oldGeneration)
        retry.updateInsecureRefreshEligibility(group, SubscriptionRefreshErrorCode.TLS_CERTIFICATE, oldGeneration)
        assertNull(state.value.pendingInsecureRefreshGroupId)
        retry.recordSecureResult(group.id, newGeneration)
        retry.updateInsecureRefreshEligibility(group, SubscriptionRefreshErrorCode.TLS_CERTIFICATE, newGeneration)
        assertEquals(group.id, state.value.pendingInsecureRefreshGroupId)
        retry.confirm(true)
        advanceUntilIdle()
        assertEquals(listOf(group.id), retries)
        assertNull(state.value.pendingInsecureRefreshGroupId)
    }

    @Test
    fun revokingActiveRetryLeavesOtherConfirmedGroupsRunnable() = runTest {
        val first = group(1)
        val second = group(2)
        val state = MutableStateFlow(SingboxSettingsUiState())
        val retries = mutableListOf<Long>()
        val stopped = CompletableDeferred<Unit>()
        val retry = InsecureSubscriptionRetry(this, state) { id ->
            retries.add(id)
            if (id == first.id) {
                try {
                    awaitCancellation()
                } finally {
                    stopped.complete(Unit)
                }
            }
        }
        listOf(first, second).forEach { group ->
            val generation = retry.beginSecureRefresh(group.id)
            retry.updateInsecureRefreshEligibility(group, SubscriptionRefreshErrorCode.TLS_CERTIFICATE, generation)
            retry.confirm(true)
        }
        advanceUntilIdle()
        assertEquals(listOf(first.id), retries)
        retry.beginSecureRefresh(first.id)
        advanceUntilIdle()
        assertTrue(stopped.isCompleted)
        assertEquals(listOf(first.id, second.id), retries)
        assertNull(state.value.pendingInsecureRefreshGroupId)
    }

    @Test
    fun deletingGroupCancelsItsActiveRetryAndIgnoresLateSecureResult() = runTest {
        val first = group(1)
        val second = group(2)
        val state = MutableStateFlow(SingboxSettingsUiState())
        val retries = mutableListOf<Long>()
        val stopped = CompletableDeferred<Unit>()
        val retry = InsecureSubscriptionRetry(this, state) { id ->
            retries.add(id)
            if (id == first.id) {
                try {
                    awaitCancellation()
                } finally {
                    stopped.complete(Unit)
                }
            }
        }
        val generation = retry.beginSecureRefresh(first.id)
        retry.updateInsecureRefreshEligibility(first, SubscriptionRefreshErrorCode.TLS_CERTIFICATE, generation)
        retry.confirm(true)
        val secondGeneration = retry.beginSecureRefresh(second.id)
        retry.updateInsecureRefreshEligibility(second, SubscriptionRefreshErrorCode.TLS_CERTIFICATE, secondGeneration)
        retry.confirm(true)
        advanceUntilIdle()
        assertEquals(listOf(first.id), retries)

        retry.forgetGroup(first.id)
        assertNull(retry.recordSecureResult(first.id, generation))
        retry.updateInsecureRefreshEligibility(first, SubscriptionRefreshErrorCode.TLS_CERTIFICATE, generation)
        advanceUntilIdle()
        assertTrue(stopped.isCompleted)
        assertEquals(listOf(first.id, second.id), retries)
        assertNull(state.value.pendingInsecureRefreshGroupId)
    }

    @Test
    fun delayedTlsErrorCannotReopenConsentAfterSecureSuccess() = runTest {
        val group = group(1)
        val state = MutableStateFlow(SingboxSettingsUiState())
        val retries = mutableListOf<Long>()
        val retry = InsecureSubscriptionRetry(this, state) { retries.add(it) }
        val first = retry.beginSecureRefresh(group.id)
        val tlsResult = requireNotNull(retry.recordSecureResult(group.id, first))
        val second = retry.beginSecureRefresh(group.id)
        val success = requireNotNull(retry.recordSecureResult(group.id, second))

        retry.updateInsecureRefreshEligibility(group, null, success)
        retry.updateInsecureRefreshEligibility(group, SubscriptionRefreshErrorCode.TLS_CERTIFICATE, tlsResult)

        assertNull(state.value.pendingInsecureRefreshGroupId)
        retry.confirm(true)
        advanceUntilIdle()
        assertEquals(emptyList<Long>(), retries)
    }

    @Test
    fun oldResultCannotRequestConsentAfterDeletedGroupIdIsReused() = runTest {
        val original = group(1)
        val replacement = original.copy(subscriptionUrl = "https://example.com/replacement")
        val state = MutableStateFlow(SingboxSettingsUiState())
        val retry = InsecureSubscriptionRetry(this, state) { }
        val oldGeneration = retry.beginSecureRefresh(original.id)
        retry.forgetGroup(original.id)
        val newGeneration = retry.beginSecureRefresh(replacement.id)

        retry.updateInsecureRefreshEligibility(original, SubscriptionRefreshErrorCode.TLS_CERTIFICATE, oldGeneration)
        assertNull(state.value.pendingInsecureRefreshGroupId)
        retry.updateInsecureRefreshEligibility(replacement, SubscriptionRefreshErrorCode.TLS_CERTIFICATE, newGeneration)
        assertEquals(replacement.id, state.value.pendingInsecureRefreshGroupId)
    }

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
