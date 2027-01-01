package ru.ozero.app.ui.settings.engines.singbox

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.lifecycle.viewModelScope
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineConfig
import ru.ozero.singboxroom.dao.ProxyChainDao
import ru.ozero.singboxroom.dao.ProxyProfileDao
import ru.ozero.singboxroom.dao.SubscriptionGroupDao
import ru.ozero.singboxroom.entity.ProxyProfile
import ru.ozero.singboxroom.entity.SubscriptionGroup
import ru.ozero.singboxsubscription.GroupSeeder
import ru.ozero.singboxsubscription.RawUpdater
import ru.ozero.singboxsubscription.SubscriptionRefreshErrorCode
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SingboxRefreshOverlapTest {
    private val dispatcher = StandardTestDispatcher()
    private val first = SubscriptionGroup(id = 1, name = "first", subscriptionUrl = "https://first.test")
    private val second = SubscriptionGroup(id = 2, name = "second", subscriptionUrl = "https://second.test")
    private val groups = mockk<SubscriptionGroupDao>()
    private val profiles = mockk<ProxyProfileDao>()
    private val chain = mockk<ProxyChainDao>()
    private val updater = mockk<RawUpdater>()
    private val context = mockk<Context>()
    private val seeder = mockk<GroupSeeder>(relaxUnitFun = true)
    private val certificate = SubscriptionRefreshErrorCode.TLS_CERTIFICATE
    private lateinit var model: SingboxEngineSettingsViewModel
    private val state get() = model.state.value

    @BeforeEach
    fun setup() {
        Dispatchers.setMain(dispatcher)
        val all = listOf(first, second)
        every { groups.getAllFlow() } returns flowOf(all)
        coEvery { groups.getAll() } returns all
        coEvery { groups.getById(any()) } answers { all.find { it.id == firstArg<Long>() } }
        every { profiles.getAllLimitedFlow(any()) } returns flowOf(emptyList())
        every { profiles.getByGroupIdLimitedFlow(any(), any()) } returns flowOf(emptyList(), emptyList())
        coEvery { profiles.getByGroupIdLimited(any(), any()) } returns emptyList()
        every { chain.getEditorStepsFlow() } returns flowOf(emptyList())
        val prefs = preferencesOf(
            stringSetPreferencesKey("singbox_dns_servers") to emptySet(),
            intPreferencesKey("singbox_sort_order") to Int.MAX_VALUE,
        )
        val store = mockk<DataStore<Preferences>> { every { data } returns flowOf(prefs) }
        model = SingboxEngineSettingsViewModel(context, store, groups, profiles, chain, updater, seeder, mockk())
        model.viewModelScope.launch { model.state.collect() }
    }

    @AfterEach
    fun cleanup() {
        model.viewModelScope.cancel()
        Dispatchers.resetMain()
    }

    @Test
    fun deletedGroupCannotStartRefreshFromLateGroupLookup() = runTest(dispatcher) {
        val lookupStarted = CompletableDeferred<Unit>()
        val releaseLookup = CompletableDeferred<Unit>()
        val remaining = kotlinx.coroutines.flow.MutableStateFlow(listOf(first, second))
        var deleted = false
        var firstLookup = true
        every { groups.getAllFlow() } returns remaining
        coEvery { groups.getById(first.id) } coAnswers {
            if (firstLookup) {
                firstLookup = false
                lookupStarted.complete(Unit)
                releaseLookup.await()
                first
            } else {
                if (deleted) null else first
            }
        }
        coEvery { seeder.deleteGroup(first, any()) } coAnswers {
            deleted = true
            remaining.value = listOf(second)
        }
        coEvery { updater.refresh(any(), any()) } returns Result.failure(IOException(certificate))

        model.onRefresh(first.id)
        advanceUntilIdle()
        assertTrue(lookupStarted.isCompleted)
        model.onDeleteGroup(first)
        advanceUntilIdle()
        assertTrue(deleted)
        assertEquals(listOf(second.id), state.groups.map { it.id })
        releaseLookup.complete(Unit)
        advanceUntilIdle()

        coVerify(exactly = 1) { seeder.deleteGroup(first, any()) }
        coVerify(exactly = 0) { updater.refresh(any(), any()) }
        assertNull(state.pendingInsecureRefreshGroupId)
        assertTrue(state.isRefreshing.isEmpty())
    }

    @Test
    fun switchingGroupsDuringDeliveryIgnoresThePreviousObserversLateSnapshot() = runTest(dispatcher) {
        val old = ProxyProfile(1L, first.id, "Old", byteArrayOf(1), 0)
        val current = ProxyProfile(2L, second.id, "Current", byteArrayOf(2), 0)
        every { profiles.getByGroupIdLimitedFlow(first.id, any()) } returns
            flowOf(listOf(old)).onEach { model.onGroupExpand(second.id) }
        every { profiles.getByGroupIdLimitedFlow(second.id, any()) } returns flowOf(listOf(current))

        model.onGroupExpand(first.id)
        advanceUntilIdle()

        assertEquals(second.id, state.expandedGroupId)
        assertEquals(mapOf(second.id to listOf(current)), state.groupProfiles)
        coVerify(exactly = 0) { updater.refresh(any(), any()) }
    }

    @Test
    fun replacingManualRefreshClearsTheCancelledGroupEvenIfItsRoomQueryCannotRun() = runTest(dispatcher) {
        coEvery { profiles.getByGroupIdLimited(first.id, any()) } coAnswers {
            currentCoroutineContext().ensureActive()
            emptyList()
        }
        var oldCancelled = false
        coEvery { updater.refresh(first, false) } coAnswers {
            try {
                awaitCancellation()
            } finally {
                oldCancelled = true
            }
        }
        coEvery { updater.refresh(second, false) } returns Result.failure(IOException("offline"))

        model.onRefresh(first.id)
        advanceUntilIdle()
        assertEquals(setOf(first.id), state.isRefreshing)
        model.onRefresh(second.id)
        advanceUntilIdle()

        assertTrue(oldCancelled)
        assertTrue(state.isRefreshing.isEmpty())
        assertEquals(mapOf(second.id to SubscriptionRefreshErrorCode.UNKNOWN), state.groupRefreshErrors)
    }

    @Test
    fun lateAutomaticPublicationCannotReplaceNewerCompletedManualResult() = runTest(dispatcher) {
        val old = ProxyProfile(10L, first.id, "Old", byteArrayOf(1), 0)
        val latest = ProxyProfile(11L, first.id, "Latest", byteArrayOf(2), 0)
        val oldSnapshotReady = CompletableDeferred<Unit>()
        val releaseOldSnapshot = CompletableDeferred<Unit>()
        var reads = 0
        var refreshes = 0
        coEvery { updater.refresh(first, false) } coAnswers {
            if (++refreshes == 1) Result.failure(IOException("timeout")) else Result.success(1)
        }
        coEvery { profiles.getByGroupIdLimited(first.id, any()) } coAnswers {
            if (++reads == 1) {
                oldSnapshotReady.complete(Unit)
                releaseOldSnapshot.await()
                listOf(old)
            } else {
                listOf(latest)
            }
        }

        try {
            model.onGroupExpand(first.id)
            advanceUntilIdle()
            assertTrue(oldSnapshotReady.isCompleted)
            model.onRefresh(first.id)
            advanceUntilIdle()
            assertEquals(2, refreshes)
            assertEquals(listOf(latest), state.groupProfiles[first.id])
            assertTrue(state.groupRefreshErrors.isEmpty())
            assertEquals(setOf(first.id), state.isRefreshing)
        } finally {
            releaseOldSnapshot.complete(Unit)
        }
        advanceUntilIdle()
        assertEquals(listOf(latest), state.groupProfiles[first.id])
        assertTrue(state.groupRefreshErrors.isEmpty())
        assertTrue(state.isRefreshing.isEmpty())
    }

    @Test
    fun earlierWaiterCanRequestTlsConsentForItsLaterRefreshResult() = runTest(dispatcher) {
        val earlierStarted = CompletableDeferred<Unit>()
        val releaseEarlier = CompletableDeferred<Unit>()
        var secureCalls = 0
        coEvery { updater.refresh(first, false) } coAnswers {
            if (++secureCalls == 1) {
                earlierStarted.complete(Unit)
                releaseEarlier.await()
                Result.failure(IOException(certificate))
            } else {
                Result.success(1)
            }
        }
        coEvery { updater.refresh(first, true) } returns Result.success(1)

        try {
            model.onGroupExpand(first.id)
            advanceUntilIdle()
            assertTrue(earlierStarted.isCompleted)
            model.onRefresh(first.id)
            advanceUntilIdle()
            assertEquals(2, secureCalls)
            assertNull(state.pendingInsecureRefreshGroupId)
        } finally {
            releaseEarlier.complete(Unit)
        }
        advanceUntilIdle()
        assertEquals(certificate, state.groupRefreshErrors[first.id])
        assertEquals(first.id, state.pendingInsecureRefreshGroupId)
        model.onConfirmInsecureRefresh(true)
        advanceUntilIdle()
        coVerify(exactly = 1) { updater.refresh(first, true) }
        assertNull(state.pendingInsecureRefreshGroupId)
        assertFalse(first.id in state.groupRefreshErrors)
    }

    @Test
    fun earlierStartedRefreshMayPublishAfterLaterStartedRefreshHasCompleted() = runTest(dispatcher) {
        val firstResult = ProxyProfile(10L, first.id, "First result", byteArrayOf(1), 0)
        val latestResult = ProxyProfile(11L, first.id, "Latest result", byteArrayOf(2), 0)
        val releaseEarlier = CompletableDeferred<Unit>()
        var stored = listOf(firstResult)
        var refreshes = 0
        coEvery { updater.refresh(first, false) } coAnswers {
            if (++refreshes == 1) {
                releaseEarlier.await()
                stored = listOf(latestResult)
                Result.success(1)
            } else {
                Result.failure(IOException(certificate))
            }
        }
        coEvery { profiles.getByGroupIdLimited(first.id, any()) } answers { stored }

        try {
            model.onGroupExpand(first.id)
            advanceUntilIdle()
            model.onRefresh(first.id)
            advanceUntilIdle()
            assertEquals(2, refreshes)
            assertEquals(listOf(firstResult), state.groupProfiles[first.id])
            assertEquals(certificate, state.groupRefreshErrors[first.id])
            assertEquals(first.id, state.pendingInsecureRefreshGroupId)
            assertEquals(setOf(first.id), state.isRefreshing)
        } finally {
            releaseEarlier.complete(Unit)
        }
        advanceUntilIdle()
        assertEquals(listOf(latestResult), state.groupProfiles[first.id])
        assertTrue(state.groupRefreshErrors.isEmpty())
        assertTrue(state.isRefreshing.isEmpty())
        assertNull(state.pendingInsecureRefreshGroupId)
        model.onConfirmInsecureRefresh(true)
        advanceUntilIdle()
        coVerify(exactly = 0) { updater.refresh(first, true) }
    }

    @Test
    fun completingAnAutomaticRefreshKeepsTheSimultaneouslyActiveManualSpinner() = runTest(dispatcher) {
        verifySpinnerOwnership(cancelOld = false)
    }

    @Test
    fun aCancelledAutomaticRefreshCannotClearTheNewManualSpinner() = runTest(dispatcher) {
        verifySpinnerOwnership(cancelOld = true)
    }

    private suspend fun TestScope.verifySpinnerOwnership(cancelOld: Boolean) {
        val oldRelease = CompletableDeferred<Unit>()
        val newRelease = CompletableDeferred<Unit>()
        var launches = 0
        var oldExited = false
        coEvery { updater.refresh(first, false) } coAnswers {
            if (++launches == 1) {
                try {
                    withContext(NonCancellable) { oldRelease.await() }
                    if (cancelOld) Result.failure(IOException("old")) else Result.success(1)
                } finally {
                    oldExited = true
                }
            } else {
                newRelease.await()
                Result.failure(IOException("offline"))
            }
        }

        try {
            model.onGroupExpand(first.id)
            advanceUntilIdle()
            assertEquals(setOf(first.id), state.isRefreshing)
            if (cancelOld) model.onCancel(refresh = true)
            model.onRefresh(first.id)
            advanceUntilIdle()
            assertEquals(2, launches)
            assertEquals(setOf(first.id), state.isRefreshing)

            oldRelease.complete(Unit)
            advanceUntilIdle()
            assertTrue(oldExited)
            assertEquals(setOf(first.id), state.isRefreshing)
            assertTrue(state.groupRefreshErrors.isEmpty())
        } finally {
            oldRelease.complete(Unit)
            newRelease.complete(Unit)
        }
        advanceUntilIdle()
        assertTrue(state.isRefreshing.isEmpty())
        assertEquals(mapOf(first.id to SubscriptionRefreshErrorCode.UNKNOWN), state.groupRefreshErrors)
    }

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
            val resume = CompletableDeferred<Unit>()
            var calls = 0
            coEvery { updater.refresh(first, false) } coAnswers {
                if (++calls == 1) {
                    resume.await()
                    if (throwOnCompletion) throw IOException()
                    Result.failure(IOException(certificate))
                } else {
                    Result.success(2)
                }
            }
            model.onGroupExpand(first.id)
            advanceUntilIdle()
            model.onGroupExpand(first.id)
            model.onGroupExpand(first.id)
            advanceUntilIdle()
            assertEquals(1, calls)
            assertEquals(setOf(first.id), state.isRefreshing)
            model.onRefresh(first.id)
            advanceUntilIdle()
            assertEquals(2, calls)
            resume.complete(Unit)
            advanceUntilIdle()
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

    @Test
    fun restoreWithoutExceptionMessageShowsTypeThenReplaysValidBundledGroups() = runTest(dispatcher) {
        val json = """{"groups":[{"name":"Sample","url":"https://sample.test"}]}"""
        every { context.assets.open("singbox/preset_groups.json") } throws IOException()
        model.onRestoreDefaults()
        advanceUntilIdle()
        assertEquals("IOException", state.restoreError)
        assertFalse(state.isRestoringDefaults)
        every { context.assets.open("singbox/preset_groups.json") } returns json.byteInputStream()
        model.onRestoreDefaults()
        advanceUntilIdle()
        assertNull(state.restoreError)
        assertFalse(state.isRestoringDefaults)
        coVerify(exactly = 1) { seeder.seedPresets(listOf(GroupSeeder.PresetGroup("Sample", "https://sample.test"))) }
    }
}
