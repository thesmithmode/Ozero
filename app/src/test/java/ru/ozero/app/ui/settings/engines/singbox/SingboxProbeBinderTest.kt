package ru.ozero.app.ui.settings.engines.singbox

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.os.IBinder
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import io.mockk.coEvery
import io.mockk.every
import io.mockk.justRun
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.PersistentLogger
import ru.ozero.enginescore.PersistentLoggers
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.SettingsRepository
import ru.ozero.enginesingbox.ISingboxEngineProcess
import ru.ozero.enginesingbox.RoutedProbeCancellation
import ru.ozero.enginesingbox.RoutedProbeResult
import ru.ozero.enginesingbox.SingboxEngine
import ru.ozero.enginesingbox.SingboxHttp204RoutedProbe
import ru.ozero.singboxfmt.KryoSerializer
import ru.ozero.singboxfmt.VLESSBean
import ru.ozero.singboxroom.dao.ProxyProfileDao
import ru.ozero.singboxroom.entity.ProxyProfile
import java.util.concurrent.TimeUnit
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

private fun candidate(id: Int) = VLESSBean().apply {
    uuid = "12345678-1234-1234-1234-123456789abc"
    serverAddress = "192.0.2.$id"
    serverPort = 443
    type = "tcp"
}

class SingboxProbeBinderTest {
    private val context = mockk<Context>()
    private val binder = mockk<IBinder>()
    private val process = mockk<ISingboxEngineProcess>()
    private val component = ComponentName("test", "probe")
    private val connection = slot<ServiceConnection>()
    private val recipient = slot<IBinder.DeathRecipient>()
    private val owner = slot<Long>()
    private val results = mutableListOf<Pair<Int, String?>>()
    private val completed = mutableListOf<Long>()
    private val testing = mutableListOf<Boolean>()
    private val flags = Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT
    private val dao = mockk<ProxyProfileDao>()
    private val runtimeProbe = SingboxServiceProfileProbe(context)
    private val service = SingboxProbeService(
        dao,
        mockk<DataStore<Preferences>> { every { data } returns flowOf(emptyPreferences()) },
        runtimeProbe,
        mockk<SettingsRepository> { every { settings } returns flowOf(SettingsModel.DEFAULT) },
    )

    init {
        every { context.bindService(any(), capture(connection), flags) } answers {
            connection.captured.onServiceConnected(component, binder)
            true
        }
        justRun { context.unbindService(any()) }
        every { binder.queryLocalInterface(any()) } returns process
        justRun { binder.linkToDeath(capture(recipient), 0) }
        every { binder.unlinkToDeath(any(), 0) } returns true
        every { process.startProxyModeIfIdle(capture(owner), any(), any()) } returns true
        every { process.stopAndWait(any(), any()) } returns true
        coEvery { dao.updateProbeResultIfCurrent(any(), any(), any(), any(), any(), any()) } answers {
            results.add(arg<Int>(3) to arg<String?>(4))
            1
        }
    }

    private val settings = SingboxProfileProbeSettings(3_000, listOf("1.1.1.1"), ipv6Enabled = true)

    private suspend fun batch(
        targets: List<SingboxProfileProbeTarget>,
        timeoutMs: Int = settings.timeoutMs,
        started: (Long) -> Unit = {},
        completed: suspend (Long, SingboxProbeOutcome) -> Unit = { _, _ -> },
    ) = (runtimeProbe as SingboxBatchProfileProbe).probeBatch(
        targets,
        settings.copy(timeoutMs = timeoutMs),
        started,
        completed,
    )

    private fun probe(count: Int = 1) = runBlocking {
        val profiles = (1..count).map { id ->
            ProxyProfile(
                id = id.toLong(),
                groupId = 1L,
                name = "probe-$id",
                beanBlob = KryoSerializer.serialize(candidate(id)),
                protocolType = SingboxEngine.PROTOCOL_VLESS,
            )
        }
        service.probeAndAutoSelect(
            profiles,
            onProfileTestingChanged = { _, active -> testing.add(active) },
            onProfileCompleted = { completed.add(it) },
            updateManualSelection = false,
        )
    }

    private fun assertFailure(reason: String) {
        assertEquals(listOf(SingboxProbeService.LATENCY_FAILED to reason), results.toList())
        assertEquals(listOf(1L), completed)
        assertEquals(false, testing.last())
    }

    private fun assertCleanup(started: Boolean) {
        verify(exactly = 1) { context.unbindService(connection.captured) }
        verify(exactly = 1) { binder.unlinkToDeath(recipient.captured, 0) }
        if (started) {
            verify(exactly = 1) { process.stopAndWait(owner.captured, 3_000L) }
        } else {
            verify(exactly = 0) { process.stopAndWait(any(), any()) }
        }
    }

    @Test
    fun terminalCallbacksBeforeConnectionReleaseBindingWithoutWaitingForTimeout() {
        val logger = mockk<PersistentLogger>(relaxUnitFun = true)
        val previous = PersistentLoggers.instance
        PersistentLoggers.instance = logger
        try {
            val callbacks = listOf<(ServiceConnection) -> Unit>(
                { it.onNullBinding(component) },
                { it.onBindingDied(component) },
                { it.onServiceDisconnected(component) },
            )
            for (callback in callbacks) {
                every { context.bindService(any(), capture(connection), flags) } answers {
                    callback(connection.captured)
                    true
                }
                probe()
                verify(exactly = 1) { context.unbindService(connection.captured) }
            }
            assertEquals(List(callbacks.size) { 1L }, completed)
            assertEquals(
                List(callbacks.size) { SingboxProbeService.LATENCY_FAILED to SingboxProbeService.PROBE_ERROR_FAILED },
                results.toList(),
            )
            verify(exactly = 0) { logger.warn(any(), match { it.contains("bind_timeout") }, null) }
            verify(exactly = 0) { process.startProxyModeIfIdle(any(), any(), any()) }
        } finally {
            PersistentLoggers.instance = previous
        }
    }

    @Test
    fun acceptedBindWithoutAnyCallbackTimesOutAndReleasesTheConnection() {
        every { context.bindService(any(), capture(connection), flags) } returns true
        probe()
        assertFailure(SingboxProbeService.PROBE_ERROR_FAILED)
        verify(exactly = 1) { context.unbindService(connection.captured) }
        verify(exactly = 0) { binder.linkToDeath(any(), any()) }
    }

    @Test
    fun deathDuringFailedStartPreventsBatchSplittingAndRetry() {
        every { process.startProxyModeIfIdle(any(), any(), any()) } answers {
            recipient.captured.binderDied()
            throw IllegalStateException("disconnected")
        }
        probe(count = 2)
        assertEquals(listOf(1L, 2L), completed)
        assertEquals(
            List(2) { SingboxProbeService.LATENCY_FAILED to SingboxProbeService.PROBE_ERROR_PROCESS_DIED },
            results.toList(),
        )
        assertCleanup(false)
    }

    @Test
    fun cancellationDuringStartReleasesBindingWithoutStoppingUnownedRuntime() {
        every { process.startProxyModeIfIdle(any(), any(), any()) } throws CancellationException("cancel start")
        assertFailsWith<CancellationException> { probe() }
        assertFailure(SingboxProbeService.PROBE_ERROR_CANCELLED)
        assertCleanup(false)
    }

    @Test
    fun deathDuringReadinessWinsOverPositiveRuntimeReply() {
        every { process.runtimeRunning() } answers {
            recipient.captured.binderDied()
            true
        }
        probe()
        assertFailure(SingboxProbeService.PROBE_ERROR_PROCESS_DIED)
        assertEquals(listOf(false), testing)
        assertCleanup(true)
    }

    @Test
    fun routedCertificateFailureBeforeDeadlineRetainsTlsCategory() {
        every { process.runtimeRunning() } returns true
        mockkConstructor(SingboxHttp204RoutedProbe::class) {
            every { anyConstructed<SingboxHttp204RoutedProbe>().probeUntil(any(), any(), any()) } returns
                RoutedProbeResult.Failure(RoutedProbeResult.Reason.TLS_CERTIFICATE)
            probe()
        }
        assertFailure(SingboxProbeService.PROBE_ERROR_TLS)
        assertCleanup(true)
    }

    @Test
    fun emptyBatchAndUnsupportedTransportDoNotAcquireRuntime() = runBlocking {
        assertTrue(batch(emptyList()).isEmpty())
        val unsupported = candidate(1).apply { type = "kcp" }
        assertEquals(SingboxProbeService.LATENCY_FAILED, runtimeProbe.probeLatencyMs(unsupported, settings))
        verify(exactly = 0) { context.bindService(any(), any(), any<Int>()) }
    }

    @Test
    fun singleProfileDistinguishesBusyRuntimeFromFailedLatency() = runBlocking {
        every { process.startProxyModeIfIdle(any(), any(), any()) } returns false
        assertEquals(LATENCY_SKIPPED_ACTIVE_RUNTIME, runtimeProbe.probeLatencyMs(candidate(1), settings))
        assertCleanup(false)
    }

    @Test
    fun singleProfileReturnsMeasuredLatencyAndStopsItsRuntime() {
        every { process.runtimeRunning() } returns true
        mockkConstructor(SingboxHttp204RoutedProbe::class) {
            every { anyConstructed<SingboxHttp204RoutedProbe>().probeUntil(any(), any(), any()) } returns
                RoutedProbeResult.Success(37)
            val latency = runBlocking { runtimeProbe.probeLatencyMs(candidate(1), settings) }
            assertEquals(37, latency)
        }
        assertCleanup(true)
    }

    @Test
    fun successfulProbeFailsWhenDeathRecipientCannotBeUnlinked() {
        every { process.runtimeRunning() } returns true
        every { binder.unlinkToDeath(any(), 0) } returns false
        mockkConstructor(SingboxHttp204RoutedProbe::class) {
            every { anyConstructed<SingboxHttp204RoutedProbe>().probeUntil(any(), any(), any()) } returns
                RoutedProbeResult.Success(37)
            val latency = runBlocking { runtimeProbe.probeLatencyMs(candidate(1), settings) }
            assertEquals(SingboxProbeService.LATENCY_FAILED, latency)
        }
        assertCleanup(true)
    }

    @Test
    fun successfulProbeFailsWhenOwnedRuntimeDoesNotStop() {
        every { process.runtimeRunning() } returns true
        every { process.stopAndWait(any(), any()) } returns false
        mockkConstructor(SingboxHttp204RoutedProbe::class) {
            every { anyConstructed<SingboxHttp204RoutedProbe>().probeUntil(any(), any(), any()) } returns
                RoutedProbeResult.Success(37)
            val latency = runBlocking { runtimeProbe.probeLatencyMs(candidate(1), settings) }
            assertEquals(SingboxProbeService.LATENCY_FAILED, latency)
        }
        assertCleanup(true)
    }

    @Test
    fun successfulProbeFailsWhenServiceCannotBeUnbound() {
        every { process.runtimeRunning() } returns true
        every { context.unbindService(any()) } throws IllegalArgumentException()
        mockkConstructor(SingboxHttp204RoutedProbe::class) {
            every { anyConstructed<SingboxHttp204RoutedProbe>().probeUntil(any(), any(), any()) } returns
                RoutedProbeResult.Success(37)
            val latency = runBlocking { runtimeProbe.probeLatencyMs(candidate(1), settings) }
            assertEquals(SingboxProbeService.LATENCY_FAILED, latency)
        }
        assertCleanup(true)
    }

    @Test
    fun oversizedConfigurationIsIsolatedBeforeBindingForItsHealthyNeighbour() = runBlocking {
        val oversized = candidate(1).apply {
            type = "ws"
            path = "/" + "x".repeat(256 * 1024)
        }
        every { process.startProxyModeIfIdle(any(), any(), any()) } returns false

        val results = batch(
            listOf(SingboxProfileProbeTarget(1, oversized), SingboxProfileProbeTarget(2, candidate(2))),
        )

        assertEquals(SingboxProbeOutcome.Failure(SingboxProbeService.PROBE_ERROR_CONFIG_TOO_LARGE), results[1L])
        assertEquals(SingboxProbeOutcome.SkippedActiveRuntime, results[2L])
        verify(exactly = 1) { context.bindService(any(), any(), flags) }
        assertCleanup(false)
    }

    @Test
    fun expiredTargetIsCompletedWithoutOpeningARoute() {
        every { process.runtimeRunning() } returns true
        val target = SingboxProfileProbeTarget(5L, candidate(5))
        val expected = SingboxProbeOutcome.Failure(SingboxProbeService.PROBE_ERROR_TIMEOUT)
        val callbacks = mutableMapOf<Long, SingboxProbeOutcome>()
        mockkConstructor(SingboxHttp204RoutedProbe::class) {
            val outcomes = runBlocking {
                batch(listOf(target), timeoutMs = 0, completed = { id, outcome -> callbacks[id] = outcome })
            }
            assertEquals(mapOf(5L to expected), outcomes)
            assertEquals(outcomes, callbacks)
            verify(exactly = 0) { anyConstructed<SingboxHttp204RoutedProbe>().probeUntil(any(), any(), any()) }
        }
        assertCleanup(true)
    }

    @Test
    fun routeFailureAfterDeadlineIsReportedAsTimeout() {
        every { process.runtimeRunning() } returns true
        mockkConstructor(SingboxHttp204RoutedProbe::class) {
            every { anyConstructed<SingboxHttp204RoutedProbe>().probeUntil(any(), any(), any()) } answers {
                TimeUnit.NANOSECONDS.sleep(secondArg<Long>() - System.nanoTime())
                RoutedProbeResult.Failure(RoutedProbeResult.Reason.CONNECT)
            }
            val outcomes = runBlocking {
                batch(listOf(SingboxProfileProbeTarget(8L, candidate(8))), timeoutMs = 200)
            }
            assertEquals(SingboxProbeOutcome.Failure(SingboxProbeService.PROBE_ERROR_TIMEOUT), outcomes[8L])
        }
        assertCleanup(true)
    }

    @Test
    fun processDeathAtTargetStartCompletesRowWithoutAttemptingHttp() {
        every { process.runtimeRunning() } returns true
        val target = SingboxProfileProbeTarget(7L, candidate(7))
        val callbacks = mutableMapOf<Long, SingboxProbeOutcome>()
        mockkConstructor(SingboxHttp204RoutedProbe::class) {
            val outcomes = runBlocking {
                batch(
                    listOf(target),
                    started = { recipient.captured.binderDied() },
                    completed = { id, outcome -> callbacks[id] = outcome },
                )
            }
            assertEquals(SingboxProbeOutcome.Failure(SingboxProbeService.PROBE_ERROR_PROCESS_DIED), callbacks[7L])
            assertEquals(callbacks, outcomes)
            verify(exactly = 0) { anyConstructed<SingboxHttp204RoutedProbe>().probeUntil(any(), any(), any()) }
        }
        assertCleanup(true)
    }

    @Nested
    inner class ProcessDeathWaitTests {
        @Test
        fun processBindingDeathWakesPendingWaitAndRejectsFutureWaits() = runTest {
            val processBinding = SingboxProbeProcessBinding(context)
            val binding = checkNotNull(processBinding.bind())
            try {
                assertTrue(processBinding.waitWhileProcessAlive(binding, 0L))
                val waiting = async(start = CoroutineStart.UNDISPATCHED) {
                    processBinding.waitWhileProcessAlive(binding, 3_000L)
                }
                assertFalse(waiting.isCompleted)
                recipient.captured.binderDied()
                assertFalse(waiting.await())
                assertFalse(processBinding.waitWhileProcessAlive(binding, 0L))
            } finally {
                binder.unlinkToDeath(recipient.captured, 0)
                context.unbindService(connection.captured)
            }
        }

        @Test
        fun deathWakesReadinessWaitAndRejectsFutureChecksOnTheSameBinding() = runTest {
            val methods = runtimeProbe.javaClass.declaredMethods
            val processBinding = SingboxProbeProcessBinding(context)
            val binding = checkNotNull(processBinding.bind())
            try {
                assertTrue(processBinding.waitWhileProcessAlive(binding, 0L))
                val ready = methods.single { it.name == "isProbeRuntimeReady" }.apply { isAccessible = true }
                val readiness = async(start = CoroutineStart.UNDISPATCHED) {
                    suspendCoroutineUninterceptedOrReturn<Boolean> { continuation ->
                        ready.invoke(runtimeProbe, binding, continuation)
                    }
                }
                assertFalse(readiness.isCompleted)
                recipient.captured.binderDied()
                assertFalse(readiness.await())
                assertFalse(processBinding.waitWhileProcessAlive(binding, 0L))
                verify(exactly = 0) { process.runtimeRunning() }
            } finally {
                binder.unlinkToDeath(recipient.captured, 0)
                context.unbindService(connection.captured)
            }
        }
    }

    @Test
    fun rejectedBindingAttemptsUnbindEvenIfAndroidAlreadyForgotIt() {
        every { context.bindService(any(), capture(connection), flags) } returns false
        every { context.unbindService(any()) } throws IllegalArgumentException()
        probe()
        assertFailure(SingboxProbeService.PROBE_ERROR_FAILED)
        verify(exactly = 1) { context.unbindService(connection.captured) }
    }

    @Test
    fun deniedBindingDoesNotUnbind() {
        every { context.bindService(any(), any(), flags) } throws SecurityException()
        probe()
        assertFailure(SingboxProbeService.PROBE_ERROR_FAILED)
        verify(exactly = 0) { context.unbindService(any()) }
    }

    @Test
    fun disconnectBeforeBindReturnsPreventsDeathRegistration() {
        every { context.bindService(any(), capture(connection), flags) } answers {
            connection.captured.onServiceConnected(component, binder)
            connection.captured.onServiceDisconnected(component)
            true
        }
        probe()
        assertFailure(SingboxProbeService.PROBE_ERROR_FAILED)
        verify(exactly = 1) { context.unbindService(connection.captured) }
        verify(exactly = 0) { binder.linkToDeath(any(), any()) }
    }

    @Test
    fun busyRuntimeIsLeftRunning() {
        every { process.startProxyModeIfIdle(any(), any(), any()) } returns false
        probe()
        assertFailure(SingboxProbeService.PROBE_ERROR_RUNTIME_BUSY)
        assertCleanup(false)
    }

    @Test
    fun deathRegistrationFailurePreventsStart() {
        every { binder.linkToDeath(capture(recipient), 0) } throws IllegalStateException()
        probe()
        assertFailure(SingboxProbeService.PROBE_ERROR_PROCESS_DIED)
        verify(exactly = 0) { process.startProxyModeIfIdle(any(), any(), any()) }
        assertCleanup(false)
    }

    @Test
    fun bindingDeathDuringStartTakesPrecedenceOverBusy() {
        every { process.startProxyModeIfIdle(any(), any(), any()) } answers {
            connection.captured.onBindingDied(component)
            recipient.captured.binderDied()
            false
        }
        probe()
        assertFailure(SingboxProbeService.PROBE_ERROR_PROCESS_DIED)
        assertCleanup(false)
    }

    @Test
    fun runtimeStartExceptionSplitsBatchAndReleasesEveryBinding() {
        every { process.startProxyModeIfIdle(any(), any(), any()) } throws IllegalStateException()
        probe(count = 2)
        assertEquals(listOf(1L, 2L), completed)
        assertEquals(
            List(2) { SingboxProbeService.LATENCY_FAILED to SingboxProbeService.PROBE_ERROR_FAILED },
            results.toList()
        )
        verify(exactly = 3) { context.unbindService(any()) }
        verify(exactly = 3) { binder.unlinkToDeath(any(), 0) }
        verify(exactly = 0) { process.stopAndWait(any(), any()) }
    }

    @Test
    fun readinessFailureStillAttemptsEveryCleanupStep() {
        every { process.runtimeRunning() } throws IllegalStateException()
        every { process.stopAndWait(any(), any()) } throws IllegalStateException()
        every { binder.unlinkToDeath(any(), any()) } throws IllegalStateException()
        every { context.unbindService(any()) } throws IllegalArgumentException()
        probe()
        assertFailure(SingboxProbeService.PROBE_ERROR_FAILED)
        assertCleanup(true)
    }

    @Test
    fun cancellationDuringReadinessStopsOwnedRuntimeAndCompletesPendingProfile() {
        every { process.runtimeRunning() } throws CancellationException()
        assertFailsWith<CancellationException> { probe() }
        assertFailure(SingboxProbeService.PROBE_ERROR_CANCELLED)
        assertCleanup(true)
    }

    @Test
    fun routedSuccessClampsOverflowAndPublishesTestingTransitions() {
        every { process.runtimeRunning() } returns true
        mockkConstructor(SingboxHttp204RoutedProbe::class) {
            every { anyConstructed<SingboxHttp204RoutedProbe>().probeUntil(any(), any(), any()) } returns
                RoutedProbeResult.Success(Long.MAX_VALUE)
            probe()
        }
        assertEquals(listOf(Int.MAX_VALUE to null), results.toList())
        assertEquals(listOf(true, false), testing)
        assertEquals(listOf(1L), completed)
        assertCleanup(true)
    }

    @Test
    fun binderDeathCancelsInFlightRouteAndOverridesIoFailure() {
        every { process.runtimeRunning() } returns true
        mockkConstructor(SingboxHttp204RoutedProbe::class) {
            every { anyConstructed<SingboxHttp204RoutedProbe>().probeUntil(any(), any(), any()) } answers {
                recipient.captured.binderDied()
                assertTrue(thirdArg<RoutedProbeCancellation>().isCancelled())
                RoutedProbeResult.Failure(RoutedProbeResult.Reason.IO)
            }
            probe()
        }
        assertFailure(SingboxProbeService.PROBE_ERROR_PROCESS_DIED)
        assertCleanup(true)
    }
}
