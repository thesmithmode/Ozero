package ru.ozero.commonvpn

import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.ProbeResult
import ru.ozero.enginescore.settings.TrafficMode
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StartSequenceProbeExceptionTest : StartSequenceFixture() {
    @Test
    fun `probe exception prevents an explicit pair from being published`() = runTest {
        val (fixture, singbox) = explicitPairFixture(TrafficMode.PROXY, ProbeResult.Success(1L))
        singbox.probeException = IllegalStateException("probe unavailable")

        fixture.coordinator.run()

        assertEquals(1, singbox.stopCalls)
        assertTrue(fixture.sessionRecorder.startedEngines.isEmpty())
        assertFalse(fixture.tunnelController.state.value is TunnelState.Connected)
        verify(exactly = 0) { fixture.engineWatchdog.startRoutedProbeWatchdog(any(), any()) }
    }

    @Test
    fun `probe cancellation propagates to the caller`() = runTest {
        val (fixture, singbox) = explicitPairFixture(TrafficMode.PROXY, ProbeResult.Success(1L))
        singbox.probeException = CancellationException("cancelled")

        assertFailsWith<CancellationException> { fixture.coordinator.run() }
    }
}
