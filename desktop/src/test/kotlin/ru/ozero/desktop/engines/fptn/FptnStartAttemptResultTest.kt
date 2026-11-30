package ru.ozero.desktop.engines.fptn

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import java.util.concurrent.TimeUnit

class FptnStartAttemptResultTest {
    @Test
    fun `startup failure with full cleanup is safe to retry`() {
        assertEquals(
            FptnDesktopConnection.StartAttemptResult.FAILED_CLEANED_UP,
            classifyFptnStartupFailure(cleanupLeaseRetained = false),
        )
    }

    @Test
    fun `startup failure retains cleanup disposition when a lease remains`() {
        assertEquals(
            FptnDesktopConnection.StartAttemptResult.FAILED_CLEANUP_LEASE_RETAINED,
            classifyFptnStartupFailure(cleanupLeaseRetained = true),
        )
    }

    @Test
    fun `active is a separate result from later runtime failure state`() {
        val completion = FptnStartAttemptCompletion()
        assertFalse(completion.future.isDone)

        completion.active()
        completion.failed(cleanupLeaseRetained = true)

        assertEquals(
            FptnDesktopConnection.StartAttemptResult.ACTIVE,
            completion.future.get(1, TimeUnit.SECONDS),
        )
    }
}
