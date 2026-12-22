package ru.ozero.desktop

import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome

internal class MainPreparedPolicyTargetsTest {
    @Test
    fun `cancelled policy start closes every target in reverse order without starting`() {
        val cancellation = DesktopEngineSwitch.Cancellation("FPTN")
        cancellation.cancel()
        val closed = mutableListOf<Int>()
        val targets = listOf(AutoCloseable { closed += 1 }, AutoCloseable { closed += 2 })
        val result = startPreparedDesktopTargets(cancellation, targets) {
            error("Cancelled policy must not start")
        }.get(5, TimeUnit.SECONDS)
        assertEquals(DesktopEngineStartOutcome.Cancelled, result)
        assertEquals(listOf(2, 1), closed)
    }

    @Test
    fun `cancelled policy start preserves pending cleanup state`() {
        val cancellation = DesktopEngineSwitch.Cancellation("FPTN")
        cancellation.cancel()
        val result = startPreparedDesktopTargets(cancellation, emptyList(), cleanupComplete = { false }) {
            error("Cancelled policy must not start")
        }.get(5, TimeUnit.SECONDS)
        assertTrue(result is DesktopEngineStartOutcome.Failed)
        assertFalse((result as DesktopEngineStartOutcome.Failed).cleanupComplete)
    }
}
