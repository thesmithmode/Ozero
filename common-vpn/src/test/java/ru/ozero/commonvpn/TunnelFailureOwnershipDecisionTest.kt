package ru.ozero.commonvpn

import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineId

class TunnelFailureOwnershipDecisionTest {
    @Test
    fun `failure captured during engine probing cannot stop the different engine selected in the same attempt`() {
        val control = TunnelController()
        control.onProbing()
        val reported = control.failureOwnership.capture()

        // The watchdog captures before reading the policy; meanwhile the startup selects an engine.
        control.onConnecting(EngineId.FPTN)
        assertNull(control.failureOwnership.record(reported, EngineId.BYEDPI, "previous probe failed"))
        assertEquals(TunnelState.Connecting(EngineId.FPTN), control.state.value)
    }

    @Test
    fun `concurrent probe reports preserve the original failed owner and reject another engine`() {
        val control = TunnelController()
        control.onProbing()
        val first = control.failureOwnership.capture()
        val duplicate = control.failureOwnership.capture()
        val different = control.failureOwnership.capture()

        val failure = assertNotNull(control.failureOwnership.record(first, EngineId.BYEDPI, "initial failure"))
        assertSame(failure, control.state.value)
        assertSame(failure, control.failureOwnership.record(duplicate, EngineId.BYEDPI, "later failure"))
        assertNull(control.failureOwnership.record(different, EngineId.FPTN, "different probe failed"))
        assertSame(failure, control.state.value)
        assertEquals("initial failure", failure.reason)
    }

    @Test
    fun `published failure cannot claim cleanup after service teardown has already claimed its stop flag`() {
        val control = TunnelController()
        control.onProbing(EngineId.BYEDPI)
        control.onConnecting(EngineId.BYEDPI)
        control.onEngineStarted(EngineId.BYEDPI, 1080)
        val attempt = control.failureOwnership.capture()
        val failure = assertNotNull(control.failureOwnership.record(attempt, EngineId.BYEDPI, "runtime failure"))

        // The service teardown barrier may take the stopping flag before the failure asks to shut down.
        val stopping = AtomicBoolean(true)
        assertFalse(control.failureOwnership.claimStop(failure) { stopping.compareAndSet(false, true) })
        assertTrue(stopping.get())
        assertSame(failure, control.state.value)
    }
}
