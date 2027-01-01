package ru.ozero.app.ui.settings.engines.singbox

import io.mockk.coEvery
import io.mockk.coVerify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineConfig
import ru.ozero.singboxsubscription.SubscriptionRefreshErrorCode
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SingboxRefreshTlsConsentTest : SingboxRefreshTestFixture() {
    @Test
    fun builtinTlsFailureDoesNotBlockCustomConsentAndFailedRetryDoesNotPromptAgain() = runTest(dispatcher) {
        val builtin = first.copy(isBuiltin = true)
        coEvery { groups.getAll() } returns listOf(builtin, second)
        coEvery { groups.getById(first.id) } returns builtin
        coEvery { updater.refresh(any(), false) } returns Result.failure(IOException(certificate))
        coEvery { updater.refresh(second, true) } throws IOException("retry failed")

        model.onRefresh()
        advanceUntilIdle()
        assertEquals(second.id, state.pendingInsecureRefreshGroupId)
        assertEquals(certificate, state.groupRefreshErrors[first.id])
        model.onConfirmInsecureRefresh(true)
        advanceUntilIdle()

        assertNull(state.pendingInsecureRefreshGroupId)
        assertEquals(SubscriptionRefreshErrorCode.UNKNOWN, state.groupRefreshErrors[second.id])
        coVerify(exactly = 0) { updater.refresh(builtin, true) }
    }

    @Test
    fun reopeningEmptyGroupDoesNotDuplicateRefreshOrResurrectAnExpiredTlsPrompt() = runTest(dispatcher) {
        for (throwOnCompletion in listOf(false, true)) {
            val finishAutomatic = CompletableDeferred<Unit>()
            val finishManual = CompletableDeferred<Unit>()
            var refreshRequests = 0
            coEvery { updater.refresh(first, false) } coAnswers {
                val automatic = ++refreshRequests == 1
                // A thrown failure reaches both callers waiting on the same flight.
                finishAutomatic.await()
                if (automatic) {
                    Result.failure(IOException(certificate))
                } else {
                    finishManual.await()
                    Result.success(2)
                }
            }
            model.onGroupExpand(first.id)
            advanceUntilIdle()
            model.onGroupExpand(first.id)
            model.onGroupExpand(first.id)
            advanceUntilIdle()
            assertEquals(1, refreshRequests)
            assertEquals(setOf(first.id), state.isRefreshing)
            model.onRefresh(first.id)
            advanceUntilIdle()
            assertEquals(2, refreshRequests)
            if (throwOnCompletion) {
                finishAutomatic.completeExceptionally(IOException())
                advanceUntilIdle()
                assertEquals(SubscriptionRefreshErrorCode.UNKNOWN, state.groupRefreshErrors[first.id])
            } else {
                finishAutomatic.complete(Unit)
                advanceUntilIdle()
                assertEquals(setOf(first.id), state.isRefreshing)
                assertNull(state.pendingInsecureRefreshGroupId)
                finishManual.complete(Unit)
                advanceUntilIdle()
                assertFalse(first.id in state.groupRefreshErrors)
            }
            assertEquals(2, refreshRequests)
            assertTrue(state.isRefreshing.isEmpty())
            assertNull(state.pendingInsecureRefreshGroupId)
            model.onConfirmInsecureRefresh(true)
            advanceUntilIdle()
            coVerify(exactly = 0) { updater.refresh(first, true) }
            model.onGroupExpand(first.id)
        }
    }

    @Test
    fun newSecureSuccessRevokesConfirmedRetryWaitingForGroupLookup() = runTest(dispatcher) {
        coEvery { updater.refresh(first, false) } returns Result.failure(IOException(certificate))
        model.onRefresh(first.id)
        advanceUntilIdle()
        assertEquals(first.id, state.pendingInsecureRefreshGroupId)

        val lookupStarted = CompletableDeferred<Unit>()
        val releaseLookup = CompletableDeferred<Unit>()
        var pauseNextLookup = true
        coEvery { groups.getById(first.id) } coAnswers {
            if (pauseNextLookup) {
                pauseNextLookup = false
                lookupStarted.complete(Unit)
                withContext(NonCancellable) { releaseLookup.await() }
            }
            first
        }
        coEvery { updater.refresh(first, true) } returns Result.success(1)
        model.onConfirmInsecureRefresh(true)
        advanceUntilIdle()
        assertTrue(lookupStarted.isCompleted)
        coEvery { updater.refresh(first, false) } returns Result.success(1)
        model.onRefresh(first.id)
        advanceUntilIdle()
        releaseLookup.complete(Unit)
        advanceUntilIdle()

        coVerify(exactly = 0) { updater.refresh(first, true) }
        assertNull(state.pendingInsecureRefreshGroupId)
        assertFalse(first.id in state.groupRefreshErrors)
        assertTrue(state.isRefreshing.isEmpty())
    }

    @Test
    fun revokedActiveInsecureRetryCannotOverwriteNewTlsFailure() = runTest(dispatcher) {
        val retryStarted = CompletableDeferred<Unit>()
        val releaseRetry = CompletableDeferred<Unit>()
        coEvery { updater.refresh(first, false) } returns Result.failure(IOException(certificate))
        coEvery { updater.refresh(first, true) } coAnswers {
            retryStarted.complete(Unit)
            withContext(NonCancellable) { releaseRetry.await() }
            Result.success(1)
        }
        model.onRefresh(first.id)
        advanceUntilIdle()
        assertEquals(first.id, state.pendingInsecureRefreshGroupId)
        model.onConfirmInsecureRefresh(true)
        advanceUntilIdle()
        assertTrue(retryStarted.isCompleted)

        model.onRefresh(first.id)
        advanceUntilIdle()
        assertEquals(first.id, state.pendingInsecureRefreshGroupId)
        assertEquals(certificate, state.groupRefreshErrors[first.id])
        releaseRetry.complete(Unit)
        advanceUntilIdle()

        assertEquals(first.id, state.pendingInsecureRefreshGroupId)
        assertEquals(certificate, state.groupRefreshErrors[first.id])
        assertTrue(state.isRefreshing.isEmpty())
    }

    @Test
    fun newSecureRefreshInvalidatesQueuedConsentWhileAnotherRetryIsInFlight() = runTest(dispatcher) {
        val resume = CompletableDeferred<Unit>()
        coEvery { updater.refresh(any(), false) } returns Result.failure(IOException(certificate))
        coEvery { updater.refresh(first, true) } coAnswers {
            resume.await()
            throw IOException()
        }
        model.onRefresh()
        advanceUntilIdle()
        assertEquals(first.id, state.pendingInsecureRefreshGroupId)
        model.onConfirmInsecureRefresh(true)
        advanceUntilIdle()
        assertEquals(second.id, state.pendingInsecureRefreshGroupId)
        model.onConfirmInsecureRefresh(true)
        coEvery { updater.refresh(second, false) } returns Result.success(1)
        model.onRefresh(second.id)
        advanceUntilIdle()
        resume.complete(Unit)
        advanceUntilIdle()
        coVerify(exactly = 0) { updater.refresh(second, true) }
        assertNull(state.pendingInsecureRefreshGroupId)
        assertEquals(mapOf(first.id to SubscriptionRefreshErrorCode.UNKNOWN), state.groupRefreshErrors)
        assertTrue(state.isRefreshing.isEmpty())
    }

    @Test
    fun cancellingAnActiveRetryDropsQueuedConsentAndRequiresFreshConfirmation() = runTest(dispatcher) {
        val third = first.copy(id = 3, name = "third", subscriptionUrl = "https://third.test")
        coEvery { groups.getAll() } returns listOf(first, second, third)
        coEvery { groups.getById(third.id) } returns third
        coEvery { updater.refresh(any(), false) } returns Result.failure(IOException(certificate))
        val release = CompletableDeferred<Unit>()
        coEvery { updater.refresh(first, true) } coAnswers {
            release.await()
            Result.success(1)
        }
        coEvery { updater.refresh(second, true) } returns Result.success(1)
        model.onRefresh()
        advanceUntilIdle()
        for (group in listOf(first, second, third)) {
            assertEquals(group.id, state.pendingInsecureRefreshGroupId)
            model.onConfirmInsecureRefresh(true)
            advanceUntilIdle()
        }
        assertEquals(setOf(first.id), state.isRefreshing)
        assertNull(state.pendingInsecureRefreshGroupId)

        model.onCancel(refresh = true)
        release.complete(Unit)
        advanceUntilIdle()
        assertTrue(state.isRefreshing.isEmpty())
        model.onRefresh(second.id)
        advanceUntilIdle()
        assertEquals(second.id, state.pendingInsecureRefreshGroupId)
        coVerify(exactly = 0) { updater.refresh(second, true) }

        model.onConfirmInsecureRefresh(true)
        advanceUntilIdle()
        coVerify(exactly = 1) { updater.refresh(second, true) }
        coVerify(exactly = 0) { updater.refresh(third, true) }
        assertNull(state.pendingInsecureRefreshGroupId)
        assertFalse(second.id in state.groupRefreshErrors)
    }

    @Test
    fun refreshingTheFirstPendingGroupAdvancesThePromptAndPreservesTheOtherError() = runTest(dispatcher) {
        coEvery { updater.refresh(any(), false) } returns Result.failure(IOException(certificate))
        model.onRefresh()
        advanceUntilIdle()
        assertEquals(first.id, state.pendingInsecureRefreshGroupId)

        coEvery { updater.refresh(first, false) } returns Result.failure(IOException())
        model.onRefresh(first.id)
        advanceUntilIdle()

        assertEquals(second.id, state.pendingInsecureRefreshGroupId)
        assertEquals(
            mapOf(first.id to SubscriptionRefreshErrorCode.UNKNOWN, second.id to certificate),
            state.groupRefreshErrors,
        )
        model.onConfirmInsecureRefresh(false)
        advanceUntilIdle()
        assertNull(state.pendingInsecureRefreshGroupId)
        coVerify(exactly = 0) { updater.refresh(any(), true) }
    }

    @Test
    fun dismissAndCancelDoNotReuseConsentOrMutateBrokenPreferences() = runTest(dispatcher) {
        model.onCancel(refresh = true)
        model.onCancel()
        advanceUntilIdle()
        assertEquals(SortOrder.BY_LATENCY, state.sortOrder)
        assertEquals(EngineConfig.Singbox.DEFAULT_DNS_SERVERS, state.dnsServers)
        coEvery { updater.refresh(any(), false) } returns Result.failure(IOException(certificate))
        model.onRefresh()
        advanceUntilIdle()
        model.onConfirmInsecureRefresh(false)
        advanceUntilIdle()
        assertEquals(second.id, state.pendingInsecureRefreshGroupId)
        model.onCancel(refresh = true)
        model.onConfirmInsecureRefresh(true)
        advanceUntilIdle()
        assertNull(state.pendingInsecureRefreshGroupId)
        coVerify(exactly = 0) { updater.refresh(any(), true) }
    }

    @Test
    fun persistedErrorCodeTakesPrecedenceOverExceptionTextWhenDecidingTlsConsent() = runTest(dispatcher) {
        coEvery { groups.getById(first.id) } returnsMany listOf(first, first.copy(lastRefreshErrorCode = certificate))
        coEvery { updater.refresh(first, false) } returns Result.failure(IOException("transport failed"))
        model.onRefresh(first.id)
        advanceUntilIdle()
        assertEquals(first.id, state.pendingInsecureRefreshGroupId)
        assertEquals(certificate, state.groupRefreshErrors[first.id])

        val failure = "HTTP_503"
        coEvery { groups.getById(first.id) } returnsMany listOf(first, first.copy(lastRefreshErrorCode = failure))
        coEvery { updater.refresh(first, false) } returns Result.failure(IOException(certificate))
        model.onRefresh(first.id)
        advanceUntilIdle()
        assertNull(state.pendingInsecureRefreshGroupId)
        assertEquals(SubscriptionRefreshErrorCode.UNKNOWN, state.groupRefreshErrors[first.id])
        model.onConfirmInsecureRefresh(true)
        advanceUntilIdle()
        coVerify(exactly = 0) { updater.refresh(first, true) }
    }

    @Test
    fun refreshingAnotherGroupDoesNotDropEarlierQueuedRetry() = runTest(dispatcher) {
        val third = first.copy(id = 3, name = "third", subscriptionUrl = "https://third.test")
        coEvery { groups.getById(third.id) } returns third
        coEvery { updater.refresh(any(), false) } returns Result.failure(IOException(certificate))
        val release = CompletableDeferred<Unit>()
        coEvery { updater.refresh(first, true) } coAnswers {
            release.await()
            Result.success(1)
        }
        coEvery { updater.refresh(second, true) } returns Result.success(1)
        model.onRefresh()
        advanceUntilIdle()
        model.onConfirmInsecureRefresh(true)
        advanceUntilIdle()
        model.onConfirmInsecureRefresh(true)
        advanceUntilIdle()

        model.onRefresh(third.id)
        advanceUntilIdle()
        assertEquals(third.id, state.pendingInsecureRefreshGroupId)
        coVerify(exactly = 0) { updater.refresh(second, true) }
        release.complete(Unit)
        advanceUntilIdle()

        coVerify(exactly = 1) { updater.refresh(second, true) }
        coVerify(exactly = 0) { updater.refresh(third, true) }
        assertEquals(mapOf(third.id to certificate), state.groupRefreshErrors)
        assertEquals(third.id, state.pendingInsecureRefreshGroupId)
    }

    private fun takePendingConfirmation(): () -> Unit {
        val retryField = model.javaClass.getDeclaredField("insecureRetry").apply { isAccessible = true }
        val retry = retryField.get(model)
        val consume = retry.javaClass.getDeclaredMethod("consumePendingInsecureRefresh")
        consume.isAccessible = true
        val consent = checkNotNull(consume.invoke(retry))
        val confirm = retry.javaClass.getDeclaredMethod("enqueueConfirmedInsecureRefresh", consent.javaClass)
        confirm.isAccessible = true
        return { confirm.invoke(retry, consent) }
    }

    @Test
    fun newerSecureRefreshInvalidatesConsentBetweenPromptDismissalAndRetrySubmission() = runTest(dispatcher) {
        coEvery { updater.refresh(first, false) } returns Result.failure(IOException(certificate))
        model.onRefresh(first.id)
        advanceUntilIdle()
        assertEquals(first.id, state.pendingInsecureRefreshGroupId)
        val confirmPreviousAttempt = takePendingConfirmation()

        model.onRefresh(first.id)
        advanceUntilIdle()
        confirmPreviousAttempt()
        advanceUntilIdle()

        coVerify(exactly = 0) { updater.refresh(first, true) }
        assertEquals(first.id, state.pendingInsecureRefreshGroupId)
        coEvery { updater.refresh(first, true) } returns Result.success(2)
        model.onConfirmInsecureRefresh(true)
        advanceUntilIdle()
        coVerify(exactly = 1) { updater.refresh(first, true) }
        assertTrue(state.groupRefreshErrors.isEmpty())
    }

    @Test
    fun replayedConfirmationCannotQueueMultipleInsecureRequests() = runTest(dispatcher) {
        coEvery { updater.refresh(first, false) } returns Result.failure(IOException(certificate))
        coEvery { updater.refresh(first, true) } returns Result.success(1)
        model.onRefresh(first.id)
        advanceUntilIdle()
        val confirm = takePendingConfirmation()

        confirm()
        confirm()
        advanceUntilIdle()

        coVerify(exactly = 1) { updater.refresh(first, true) }
        assertNull(state.pendingInsecureRefreshGroupId)
        assertTrue(state.groupRefreshErrors.isEmpty())
        assertTrue(state.isRefreshing.isEmpty())
    }

    @Test
    fun missingGroupDuringErrorLookupFallsBackToFailureThenSecureRetryClearsPrompt() = runTest(dispatcher) {
        coEvery { groups.getById(first.id) } returnsMany listOf(first, null, first)
        coEvery { updater.refresh(first, false) } returns Result.failure(IOException(certificate))
        model.onRefresh(first.id)
        advanceUntilIdle()
        assertEquals(first.id, state.pendingInsecureRefreshGroupId)
        assertEquals(certificate, state.groupRefreshErrors[first.id])
        coEvery { updater.refresh(first, false) } returns Result.success(1)
        model.onRefresh(first.id)
        advanceUntilIdle()
        assertNull(state.pendingInsecureRefreshGroupId)
        assertTrue(state.groupRefreshErrors.isEmpty())
    }
}
