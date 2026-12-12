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
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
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
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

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
    private val service = SingboxProbeService(
        dao,
        mockk<DataStore<Preferences>> { every { data } returns flowOf(emptyPreferences()) },
        context,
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

    private fun probe(count: Int = 1) = runBlocking {
        val profiles = (1..count).map { id ->
            ProxyProfile(
                id = id.toLong(),
                groupId = 1L,
                name = "probe-$id",
                beanBlob = KryoSerializer.serialize(
                    VLESSBean().apply {
                        uuid = "12345678-1234-1234-1234-123456789abc"
                        serverAddress = "192.0.2.$id"
                        serverPort = 443
                        type = "tcp"
                    },
                ),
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
