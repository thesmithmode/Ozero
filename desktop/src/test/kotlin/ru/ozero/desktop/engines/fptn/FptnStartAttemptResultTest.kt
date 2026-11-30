package ru.ozero.desktop.engines.fptn

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import org.junit.jupiter.api.Test
import java.util.concurrent.TimeUnit

class FptnStartAttemptResultTest {
    @Test
    fun `startup failure with full cleanup is safe to retry`() {
        val completion = FptnStartAttemptCompletion()
        completion.complete(DesktopEngineStartOutcome.Failed(cleanupComplete = true))
        assertEquals(
            DesktopEngineStartOutcome.Failed(cleanupComplete = true),
            completion.future.get(1, TimeUnit.SECONDS),
        )
    }

    @Test
    fun `startup failure retains cleanup disposition when a lease remains`() {
        val completion = FptnStartAttemptCompletion()
        completion.complete(DesktopEngineStartOutcome.Failed(cleanupComplete = false))
        assertEquals(
            DesktopEngineStartOutcome.Failed(cleanupComplete = false),
            completion.future.get(1, TimeUnit.SECONDS),
        )
    }

    @Test
    fun `active is a separate result from later runtime failure state`() {
        val completion = FptnStartAttemptCompletion()
        assertFalse(completion.future.isDone)

        completion.active()
        completion.complete(DesktopEngineStartOutcome.Failed(cleanupComplete = false))

        assertEquals(
            DesktopEngineStartOutcome.Started,
            completion.future.get(1, TimeUnit.SECONDS),
        )
    }
}
