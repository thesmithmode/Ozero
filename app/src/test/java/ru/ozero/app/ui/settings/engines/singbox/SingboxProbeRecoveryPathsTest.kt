package ru.ozero.app.ui.settings.engines.singbox

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.singboxfmt.KryoSerializer
import ru.ozero.singboxfmt.VLESSBean
import ru.ozero.singboxroom.dao.ProxyProfileDao
import ru.ozero.singboxroom.entity.ProxyProfile
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class SingboxProbeRecoveryPathsTest {
    private val dao = mockk<ProxyProfileDao>()
    private val prefs = mockk<DataStore<Preferences>> { every { data } returns flowOf(emptyPreferences()) }
    private val profile = ProxyProfile(
        id = 12L, groupId = 3L, name = "test", protocolType = 0,
        beanBlob = KryoSerializer.serialize(
            VLESSBean().apply {
                uuid = "12345678-1234-1234-1234-123456789abc"
                serverAddress = "192.0.2.1"
                serverPort = 443
                type = "tcp"
            },
        ),
    )
    private val dispatcher = StandardTestDispatcher()
    private val attempts = mutableListOf<String?>()
    private val probe = SingboxProbeService(
        dao,
        prefs,
        SingboxProfileProbe { _, _ -> 17 },
        probeDispatcher = dispatcher,
    )

    @Test
    fun transientWriteFailureRetriesMeasuredLatencyBeforeCompleting() = runTest(dispatcher) {
        val completed = mutableListOf<Long>()
        val states = mutableListOf<Boolean>()
        val latencies = mutableListOf<Int>()
        coEvery { dao.updateProbeResultIfCurrent(any(), any(), any(), any(), any(), any()) } answers {
            latencies += arg<Int>(3)
            if (latencies.size == 1) error("busy")
            1
        }
        probe.probeAndAutoSelect(listOf(profile), { _, active -> states += active }, { completed += it }, false)
        assertEquals(listOf(17, 17), latencies)
        assertEquals(listOf(true, false), states)
        assertEquals(listOf(profile.id), completed)
    }

    @Test
    fun cancellationDuringWriteSurvivesTerminalWriteAndObserverFailures() = runTest(dispatcher) {
        val states = mutableListOf<Boolean>()
        val completed = mutableListOf<Long>()
        coEvery { dao.updateProbeResultIfCurrent(any(), any(), any(), any(), any(), any()) } answers {
            attempts.add(arg<String?>(4))
            if (attempts.size == 1) throw CancellationException("cancel write")
            error("offline")
        }
        val exception = assertFailsWith<CancellationException> {
            probe.probeAndAutoSelect(
                listOf(profile),
                { _, active ->
                    states += active
                    if (!active) error("detached")
                },
                {
                    completed += it
                    error("detached")
                },
            )
        }
        assertEquals("cancel write", exception.message)
        assertEquals(listOf(null, SingboxProbeService.PROBE_ERROR_CANCELLED), attempts)
        assertEquals(listOf(true, false), states)
        assertEquals(listOf(profile.id), completed)
    }

    @Test
    fun unsupportedWriteFailureStillCompletesButCancellationPropagates() = runTest(dispatcher) {
        val rejected = profile.copy(protocolType = -100, beanBlob = byteArrayOf())
        val completed = mutableListOf<Long>()
        coEvery { dao.updateProbeResultIfCurrent(any(), any(), any(), any(), any(), any()) } answers {
            attempts.add(arg<String?>(4))
            if (attempts.size == 1) error("offline")
            throw CancellationException("cancel rejection")
        }
        probe.probeAndAutoSelect(listOf(rejected), onProfileCompleted = { completed += it })
        assertFailsWith<CancellationException> {
            probe.probeAndAutoSelect(listOf(rejected), onProfileCompleted = { completed += it })
        }
        assertEquals(List<String?>(2) { SingboxProbeService.PROBE_ERROR_UNSUPPORTED }, attempts)
        assertEquals(listOf(profile.id), completed)
    }

    @Test
    fun legacyProbeExceptionIsPersistedAndCancellationMarksPendingRow() = runTest(dispatcher) {
        coEvery { dao.updateProbeResultIfCurrent(any(), any(), any(), any(), any(), any()) } answers {
            attempts.add(arg<String?>(4))
            1
        }
        val failing = SingboxProbeService(
            dao,
            prefs,
            SingboxProfileProbe { _, _ ->
                if (attempts.isEmpty()) error("no route")
                throw CancellationException("stop")
            },
            probeDispatcher = dispatcher,
        )
        failing.probeAndAutoSelect(listOf(profile))
        assertFailsWith<CancellationException> { failing.probeAndAutoSelect(listOf(profile)) }
        assertEquals(
            listOf<String?>(SingboxProbeService.PROBE_ERROR_FAILED, SingboxProbeService.PROBE_ERROR_CANCELLED),
            attempts,
        )
    }
}
