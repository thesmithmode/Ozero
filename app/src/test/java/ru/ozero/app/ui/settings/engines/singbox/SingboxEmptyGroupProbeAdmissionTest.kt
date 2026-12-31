package ru.ozero.app.ui.settings.engines.singbox

import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.singboxroom.dao.ProxyProfileDao
import ru.ozero.singboxroom.dao.SubscriptionGroupDao
import ru.ozero.singboxroom.entity.ProxyProfile
import ru.ozero.singboxroom.entity.SubscriptionGroup
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SingboxEmptyGroupProbeAdmissionTest {
    @Test
    fun `failed group lookup does not interrupt a running test`() = runTest {
        val harness = Harness(this)
        val held = harness.holdProbe(1L)
        harness.failAdmission(2L, IllegalStateException("database unavailable"))
        harness.actions.onPing(1L)
        runCurrent()
        held.started.await()
        try {
            harness.actions.onPing(2L)
            runCurrent()
            assertEquals(setOf(1L), harness.state.value.isPinging)
            assertEquals(listOf(listOf(1L)), harness.probeCalls)
            assertFalse(held.cancelled.isCompleted)
        } finally {
            held.release.complete(Unit)
        }
        advanceUntilIdle()
        assertTrue(harness.state.value.isPinging.isEmpty())
    }

    @Test
    fun `cancellation from group lookup cancels admission`() = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        val harness = Harness(scope)
        val release = CompletableDeferred<Unit>()
        harness.failAdmission(2L, CancellationException("cancelled"), release)
        try {
            harness.actions.onPing(2L)
            runCurrent()
            val admission = scope.coroutineContext[Job]!!.children.single()
            release.complete(Unit)
            runCurrent()
            assertTrue(admission.isCancelled)
            assertTrue(harness.probeCalls.isEmpty())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `empty group does not interrupt a populated group test`() = runTest {
        val harness = Harness(this)
        val held = harness.holdProbe(1L)
        harness.actions.onPing(1L)
        runCurrent()
        held.started.await()
        try {
            assertEquals(setOf(1L), harness.state.value.isPinging)
            harness.actions.onPing(2L)
            runCurrent()
            assertEquals(setOf(1L), harness.state.value.isPinging)
            assertEquals(listOf(listOf(1L)), harness.probeCalls)
            assertFalse(held.cancelled.isCompleted)
        } finally {
            held.release.complete(Unit)
        }
        advanceUntilIdle()
        assertTrue(harness.state.value.isPinging.isEmpty())
        assertFalse(held.cancelled.isCompleted)
    }

    @Test
    fun `a later empty request does not supersede a pending populated request`() = runTest {
        val harness = Harness(this)
        val pending = harness.holdAdmission(1L)
        harness.actions.onPing(1L)
        runCurrent()
        try {
            assertTrue(pending.started.isCompleted)
            harness.actions.onPing(2L)
            runCurrent()
            assertTrue(harness.probeCalls.isEmpty())
        } finally {
            pending.release.complete(Unit)
        }
        advanceUntilIdle()
        assertEquals(listOf(listOf(1L)), harness.probeCalls)
    }

    @Test
    fun `older slow admission cannot interrupt a newer accepted populated request`() = runTest {
        val harness = Harness(this)
        val pending = harness.holdAdmission(1L)
        val held = harness.holdProbe(3L)
        harness.actions.onPing(1L)
        runCurrent()
        try {
            assertTrue(pending.started.isCompleted)
            harness.actions.onPing(3L)
            runCurrent()
            held.started.await()
            pending.release.complete(Unit)
            runCurrent()
            assertEquals(listOf(listOf(3L)), harness.probeCalls)
            assertEquals(setOf(3L), harness.state.value.isPinging)
            assertFalse(held.cancelled.isCompleted)
        } finally {
            pending.release.complete(Unit)
            held.release.complete(Unit)
        }
        advanceUntilIdle()
        assertTrue(harness.state.value.isPinging.isEmpty())
    }

    @Test
    fun `accepted group reads current targets after previous test cleanup completes`() = runTest {
        val harness = Harness(this)
        val held = harness.holdProbe(1L, holdCleanup = true)
        harness.actions.onPing(1L)
        runCurrent()
        held.started.await()
        try {
            harness.actions.onPing(3L)
            runCurrent()
            held.cleanupStarted.await()
            // The catalogue changed while the previous operation still owns the probe mutex.
            harness.replaceTargets(3L, 33L)
        } finally {
            held.release.complete(Unit)
            held.releaseCleanup.complete(Unit)
        }
        advanceUntilIdle()
        assertEquals(listOf(listOf(1L), listOf(33L)), harness.probeCalls)
    }

    @ParameterizedTest
    @ValueSource(strings = ["cancel", "all", "auto"])
    fun `explicit cancel and newer all-group or automatic requests invalidate pending admissions`(
        action: String,
    ) = runTest {
        val harness = Harness(this)
        val pending = harness.holdAdmission(1L)
        harness.actions.onPing(1L)
        runCurrent()
        try {
            assertTrue(pending.started.isCompleted)
            when (action) {
                "cancel" -> harness.actions.cancel()
                "all" -> harness.actions.onPing()
                "auto" -> harness.actions.onAutoSelectBest()
            }
            advanceUntilIdle()
        } finally {
            pending.release.complete(Unit)
        }
        advanceUntilIdle()
        val expected = if (action == "cancel") emptyList() else listOf(listOf(3L))
        assertEquals(expected, harness.probeCalls)
        assertTrue(harness.state.value.isPinging.isEmpty())
    }

    private class Harness(scope: CoroutineScope) {
        private val groups = mockk<SubscriptionGroupDao>()
        private val profiles = mockk<ProxyProfileDao>()
        private val service = mockk<SingboxProbeService>()
        private val entries = mutableMapOf(1L to listOf(profile(1L)), 2L to emptyList(), 3L to listOf(profile(3L)))
        private val holds = mutableMapOf<Long, HeldProbe>()
        val probeCalls = mutableListOf<List<Long>>()
        val state = MutableStateFlow(SingboxSettingsUiState())
        val actions = SingboxSettingsProbes(scope, state, groups, profiles, service)

        init {
            for ((id, rows) in entries) {
                coEvery { profiles.countByGroupId(id) } returns rows.size
                coEvery { profiles.getByGroupId(id) } returns rows
                coEvery { profiles.getByGroupIdLimited(id, any()) } returns rows
            }
            coEvery { groups.getAll() } returns listOf(SubscriptionGroup(id = 3L, name = "Group", subscriptionUrl = ""))
            coEvery { profiles.getAutoCandidatesByGroupId(3L, any()) } returns entries.getValue(3L)
            coEvery { service.probeAndAutoSelect(any(), any(), any(), any()) } coAnswers {
                val ids = firstArg<List<ProxyProfile>>().map { it.id }
                probeCalls += ids
                holds[ids.singleOrNull()]?.let { held ->
                    held.started.complete(Unit)
                    try {
                        held.release.await()
                    } finally {
                        if (!currentCoroutineContext().isActive) {
                            held.cancelled.complete(Unit)
                            if (held.holdCleanup) {
                                withContext(NonCancellable) {
                                    held.cleanupStarted.complete(Unit)
                                    held.releaseCleanup.await()
                                }
                            }
                        }
                    }
                }
            }
        }

        fun holdAdmission(id: Long): PendingAdmission = PendingAdmission().also { pending ->
            coEvery { profiles.countByGroupId(id) } coAnswers {
                pending.started.complete(Unit)
                pending.release.await()
                entries.getValue(id).size
            }
        }

        fun failAdmission(id: Long, error: Exception, release: CompletableDeferred<Unit>? = null) {
            coEvery { profiles.countByGroupId(id) } coAnswers {
                release?.await()
                throw error
            }
        }

        fun holdProbe(id: Long, holdCleanup: Boolean = false): HeldProbe = HeldProbe(holdCleanup).also {
            holds[id] = it
        }

        fun replaceTargets(groupId: Long, profileId: Long) {
            val rows = listOf(ProxyProfile(profileId, groupId, "Fixture $profileId", byteArrayOf(), 0))
            entries[groupId] = rows
            coEvery { profiles.countByGroupId(groupId) } returns rows.size
            coEvery { profiles.getByGroupId(groupId) } returns rows
            coEvery { profiles.getByGroupIdLimited(groupId, any()) } returns rows
        }

        private fun profile(id: Long) = ProxyProfile(id, id, "Fixture $id", byteArrayOf(), 0)
    }

    private class PendingAdmission {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
    }

    private class HeldProbe(val holdCleanup: Boolean) {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val cleanupStarted = CompletableDeferred<Unit>()
        val releaseCleanup = CompletableDeferred<Unit>()
    }
}
