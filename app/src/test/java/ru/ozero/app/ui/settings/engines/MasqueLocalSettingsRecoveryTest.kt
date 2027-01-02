package ru.ozero.app.ui.settings.engines

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.lifecycle.viewModelScope
import io.mockk.confirmVerified
import io.mockk.mockk
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.enginemasque.MasqueProfileStore
import ru.ozero.enginemasque.MasqueRuntime
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class MasqueLocalSettingsRecoveryTest {
    @TempDir
    lateinit var directory: File

    @Test
    fun successfulLocalWriteRestartsFailedReadAndResumesObservation() = runTest {
        withSettings(failReads = 1) { fixture ->
            val vm = fixture.vm
            assertTrue(vm.state.value.loaded)
            assertTrue(vm.state.value.error)
            assertTrue(vm.state.value.autoEnabled)
            assertEquals(1, fixture.faults.reads)

            vm.setAutoEnabled(false)
            runCurrent()
            assertFalse(fixture.durable.settings().first().autoEnabled)
            assertFalse(vm.state.value.busy)
            assertFalse(vm.state.value.autoEnabled)
            assertFalse(vm.state.value.error)
            assertEquals(2, fixture.faults.reads)
            assertEquals(1, fixture.faults.writes)

            fixture.durable.setAutoEnabled(true)
            runCurrent()
            assertTrue(vm.state.value.autoEnabled)
            assertFalse(vm.state.value.error)
            assertEquals(2, fixture.faults.reads)
            assertEquals(1, fixture.faults.writes)
        }
    }

    @Test
    fun secondReadFailureAndRefusedWriteStayVisibleUntilAnotherSuccessfulWrite() = runTest {
        withSettings(failReads = 2) { fixture ->
            val vm = fixture.vm
            vm.setAutoEnabled(false)
            runCurrent()
            assertFalse(fixture.durable.settings().first().autoEnabled)
            assertTrue(vm.state.value.error)
            assertFalse(vm.state.value.busy)
            assertEquals(2, fixture.faults.reads)
            assertEquals(1, fixture.faults.writes)

            fixture.faults.rejectWrite = true
            vm.setAutoEnabled(false)
            runCurrent()
            assertTrue(vm.state.value.error)
            assertFalse(vm.state.value.busy)
            assertFalse(fixture.durable.settings().first().autoEnabled)
            assertEquals(2, fixture.faults.reads)
            assertEquals(1, fixture.faults.writes)
            advanceTimeBy(10_000)
            runCurrent()
            assertEquals(2, fixture.faults.reads)

            fixture.faults.rejectWrite = false
            vm.setAutoEnabled(false)
            runCurrent()
            assertFalse(vm.state.value.autoEnabled)
            assertFalse(vm.state.value.error)
            assertFalse(vm.state.value.busy)
            assertEquals(3, fixture.faults.reads)
            assertEquals(2, fixture.faults.writes)
        }
    }

    @Test
    fun ordinaryWriteRefusalDoesNotRestartHealthyObservationAndRetryPersists() = runTest {
        withSettings(failReads = 0) { fixture ->
            val vm = fixture.vm
            fixture.faults.rejectWrite = true
            vm.setAutoEnabled(false)
            runCurrent()
            assertTrue(fixture.durable.settings().first().autoEnabled)
            assertTrue(vm.state.value.error)
            assertTrue(vm.state.value.autoEnabled)
            assertFalse(vm.state.value.busy)
            assertEquals(1, fixture.faults.reads)
            assertEquals(0, fixture.faults.writes)

            fixture.faults.rejectWrite = false
            vm.setAutoEnabled(false)
            runCurrent()
            assertFalse(fixture.durable.settings().first().autoEnabled)
            assertFalse(vm.state.value.autoEnabled)
            assertFalse(vm.state.value.error)
            assertFalse(vm.state.value.busy)
            assertEquals(1, fixture.faults.reads)
            assertEquals(1, fixture.faults.writes)
        }
    }

    @Test
    fun cancelledLocalWriteDoesNotRequestAnotherReadOrReportCompletion() = runTest {
        withSettings(failReads = 1) { fixture ->
            val vm = fixture.vm
            fixture.faults.cancelWrite = true
            vm.setAutoEnabled(false)
            runCurrent()
            assertTrue(fixture.durable.settings().first().autoEnabled)
            assertTrue(vm.state.value.error)
            assertFalse(vm.state.value.busy)
            assertEquals(1, fixture.faults.reads)
            assertEquals(0, fixture.faults.writes)

            fixture.faults.cancelWrite = false
            vm.setAutoEnabled(false)
            runCurrent()
            assertFalse(vm.state.value.autoEnabled)
            assertFalse(vm.state.value.error)
            assertEquals(2, fixture.faults.reads)
            assertEquals(1, fixture.faults.writes)
        }
    }

    @Test
    fun leavingFailedReadAndReopeningObservesDurableSettingsWithoutAnotherWrite() = runTest {
        withSettings(failReads = 1) { fixture ->
            val vm = fixture.vm
            assertTrue(vm.state.value.error)
            fixture.subscription.cancel()
            runCurrent()
            advanceTimeBy(5_001)
            runCurrent()
            fixture.durable.setAutoEnabled(false)
            runCurrent()
            assertEquals(1, fixture.faults.reads)

            backgroundScope.launch { vm.state.collect() }
            runCurrent()
            assertFalse(vm.state.value.autoEnabled)
            assertFalse(vm.state.value.error)
            assertEquals(2, fixture.faults.reads)
            assertEquals(0, fixture.faults.writes)
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun lateReadFailureAfterSuccessfulLocalWriteUsesReceiptOnlyOnce(refuseFreshRead: Boolean) = runTest {
        withSettings(failReads = 0) { fixture ->
            val vm = fixture.vm
            fixture.subscription.cancel()
            runCurrent()
            advanceTimeBy(5_001)
            runCurrent()

            val lateFailure = CompletableDeferred<Unit>()
            fixture.faults.delayedReadFailure = lateFailure
            backgroundScope.launch { vm.state.collect() }
            runCurrent()
            assertEquals(2, fixture.faults.reads)
            assertTrue(vm.state.value.loaded)
            assertTrue(vm.state.value.autoEnabled)

            vm.setAutoEnabled(false)
            runCurrent()
            assertFalse(fixture.durable.settings().first().autoEnabled)
            assertEquals(1, fixture.faults.writes)

            if (refuseFreshRead) fixture.faults.rejectReadsThrough = 3
            lateFailure.complete(Unit)
            runCurrent()
            if (refuseFreshRead) {
                assertTrue(vm.state.value.error)
                assertEquals(3, fixture.faults.reads)
                assertEquals(1, fixture.faults.writes)
                advanceTimeBy(10_000)
                runCurrent()
                assertEquals(3, fixture.faults.reads)

                vm.setAutoEnabled(false)
                runCurrent()
            }
            assertFalse(vm.state.value.autoEnabled)
            assertFalse(vm.state.value.error)
            assertFalse(vm.state.value.busy)
            assertEquals(if (refuseFreshRead) 4 else 3, fixture.faults.reads)
            assertEquals(if (refuseFreshRead) 2 else 1, fixture.faults.writes)
        }
    }

    private suspend fun TestScope.withSettings(
        failReads: Int,
        block: suspend TestScope.(Fixture) -> Unit,
    ) {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val prefs = PreferenceDataStoreFactory.create(scope = scope) {
            File(directory, "masque.preferences_pb")
        }
        val durable = MasqueProfileStore(prefs)
        val faults = FaultPrefs(prefs, failReads)
        val runtime = mockk<MasqueRuntime>()
        val vm = MasqueSettingsViewModel(MasqueProfileStore(faults), runtime)
        try {
            durable.setAutoEnabled(true)
            val subscription = backgroundScope.launch { vm.state.collect() }
            runCurrent()
            block(Fixture(durable, faults, vm, subscription))
            confirmVerified(runtime)
        } finally {
            vm.viewModelScope.cancel()
            scope.cancel()
            runCurrent()
            Dispatchers.resetMain()
        }
    }

    private data class Fixture(
        val durable: MasqueProfileStore,
        val faults: FaultPrefs,
        val vm: MasqueSettingsViewModel,
        val subscription: Job,
    )

    private class FaultPrefs(
        private val delegate: DataStore<Preferences>,
        failReads: Int,
    ) : DataStore<Preferences> {
        var rejectReadsThrough = failReads
        var reads = 0
            private set
        var writes = 0
            private set
        var rejectWrite = false
        var cancelWrite = false
        var delayedReadFailure: CompletableDeferred<Unit>? = null

        override val data: Flow<Preferences> = flow {
            reads += 1
            if (reads <= rejectReadsThrough) throw IOException("preferences read unavailable")
            delayedReadFailure?.let { failure ->
                delayedReadFailure = null
                failure.await()
                throw IOException("delayed preferences read unavailable")
            }
            emitAll(delegate.data)
        }

        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
            if (cancelWrite) throw CancellationException("cancelled local settings write")
            if (rejectWrite) throw IOException("preferences write unavailable")
            return delegate.updateData(transform).also { writes += 1 }
        }
    }
}
