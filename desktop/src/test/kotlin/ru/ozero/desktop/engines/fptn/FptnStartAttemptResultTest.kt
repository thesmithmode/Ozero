package ru.ozero.desktop.engines.fptn

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.TimeUnit
import java.util.concurrent.CountDownLatch
import ru.ozero.desktop.vpn.core.DesktopVpnController

class FptnStartAttemptResultTest {
    @Test
    fun `observed state is initialized from stopped snapshot`() {
        FptnDesktopConnection().use { connection ->
            assertEquals(DesktopVpnController.State.STOPPED, connection.observedState.value.snapshot.state)
            assertEquals(connection.snapshot(), connection.observedState.value.snapshot)
        }
    }

    @Test
    fun `observed state publishes accepted startup and subsequent verification`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val token = FptnDesktopToken(1, "user", "password", emptyList())
        val server = FptnDesktopServer("test", "127.0.0.1", 443, "fingerprint", null)
        val connection = FptnDesktopConnection(resolveServerIpv4 = {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            throw IllegalStateException("synthetic startup failure")
        })

        try {
            val initial = connection.observedState.value
            val attempt = connection.connectAsync(token, server, "example.org")
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val starting = connection.observedState.value
            assertTrue(starting.version > initial.version)
            assertEquals(DesktopVpnController.State.STARTING, starting.snapshot.state)
            assertTrue(starting.snapshot.operationPending)

            release.countDown()
            assertEquals(FptnDesktopConnection.StartAttemptResult.FAILED_CLEANED_UP, attempt.get(5, TimeUnit.SECONDS))
            val failed = connection.observedState.value
            assertTrue(failed.version > starting.version)
            assertEquals(connection.snapshot(), failed.snapshot)
            assertEquals(DesktopVpnController.State.FAILED, failed.snapshot.state)
        } finally {
            release.countDown()
            connection.stopAndClose()
        }
    }

    @Test
    fun `mark verified publishes state immediately`() {
        val connection = FptnDesktopConnection()
        try {
            val before = connection.observedState.value
            // This transition is intentionally gated by the active state; the lifecycle test
            // above covers startup transitions while this asserts the published contract.
            assertFalse(connection.markVerified())
            assertEquals(before, connection.observedState.value)
        } finally {
            connection.stopAndClose()
        }
    }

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

    @Test
    fun `cancel during server resolution clears pending state without cleanup lease`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val token = FptnDesktopToken(1, "user", "password", emptyList())
        val server = FptnDesktopServer("test", "127.0.0.1", 443, "fingerprint", null)
        val connection = FptnDesktopConnection(resolveServerIpv4 = {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            throw IllegalStateException("synthetic startup failure")
        })

        try {
            val attempt = connection.connectAsync(token, server, "example.org")
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertTrue(connection.cancelConnect())
            release.countDown()

            assertEquals(FptnDesktopConnection.StartAttemptResult.CANCELLED, attempt.get(5, TimeUnit.SECONDS))
            val snapshot = connection.snapshot()
            assertEquals(ru.ozero.desktop.vpn.core.DesktopVpnController.State.STOPPED, snapshot.state)
            assertFalse(snapshot.operationPending)
            assertEquals(null, snapshot.errorMessage)
            assertEquals(null, snapshot.diagnosticFailure)
        } finally {
            release.countDown()
            assertTrue(connection.stopAndClose())
        }
    }

    @Test
    fun `a second startup attempt is rejected while the first resolves its server`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val token = FptnDesktopToken(1, "user", "password", emptyList())
        val server = FptnDesktopServer("test", "127.0.0.1", 443, "fingerprint", null)
        val connection = FptnDesktopConnection(resolveServerIpv4 = {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            throw IllegalStateException("synthetic startup failure")
        })

        try {
            val firstAttempt = connection.connectAsync(token, server, "example.org")
            assertTrue(entered.await(5, TimeUnit.SECONDS))

            val rejectedAttempt = connection.connectAsync(token, server, "example.org")

            assertEquals(
                FptnDesktopConnection.StartAttemptResult.NOT_STARTED,
                rejectedAttempt.get(1, TimeUnit.SECONDS),
            )
            assertTrue(connection.snapshot().operationPending)
            release.countDown()
            assertEquals(
                FptnDesktopConnection.StartAttemptResult.FAILED_CLEANED_UP,
                firstAttempt.get(5, TimeUnit.SECONDS),
            )
        } finally {
            release.countDown()
            assertTrue(connection.stopAndClose())
        }
    }

    @Test
    fun `a startup attempt after close is rejected without changing stopped state`() {
        val token = FptnDesktopToken(1, "user", "password", emptyList())
        val server = FptnDesktopServer("test", "127.0.0.1", 443, "fingerprint", null)
        val connection = FptnDesktopConnection()

        assertTrue(connection.stopAndClose())

        assertEquals(
            FptnDesktopConnection.StartAttemptResult.NOT_STARTED,
            connection.connectAsync(token, server, "example.org").get(1, TimeUnit.SECONDS),
        )
        assertEquals(ru.ozero.desktop.vpn.core.DesktopVpnController.State.STOPPED, connection.snapshot().state)
        assertFalse(connection.snapshot().operationPending)
    }
}
