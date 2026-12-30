package ru.ozero.desktop.engines.warp

import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import ru.ozero.desktop.vpn.linux.LinuxHelperBrokerException
import ru.ozero.desktop.vpn.routing.RouteConfigurationException

class DesktopWarpConnectionStartupAttemptTest {
    @Test
    fun `Windows proof cannot verify a replacement WARP generation`() {
        WarpStartupRoutingScenarios.verifyWindowsProbeGeneration()
    }

    @Test
    fun `Windows IPv4-only full tunnel does not activate a retired SOCKS route`() {
        WarpStartupRoutingScenarios.verifyWindowsIpv4OnlyDisablesRetiredSocksRoute()
    }

    @Test
    fun `Windows IPv6-only full tunnel does not expose an IPv4-only WARP SOCKS endpoint`() {
        WarpStartupRoutingScenarios.verifyWindowsIpv6OnlyDisablesRoutedSocks()
    }

    @Test
    fun `egress route plan preserves endpoint bypass without owning system routes`() {
        WarpStartupRoutingScenarios.verifyEgressRouteOwnership()
    }

    @Test
    fun `Linux helper readiness follows peer handshake verification`() {
        WarpStartupRoutingScenarios.verifyLinuxHandshakeReadiness()
    }

    @Test
    fun `egress target is published only after adapter readiness`() {
        WarpStartupRoutingScenarios.verifyEgressTargetReadiness()
    }

    @Test
    fun `clean routing conflict passes consent on retry and closes the egress before returning`() {
        WarpStartupRoutingScenarios.verifyEgressHandoverRetry()
    }

    @Test
    fun `Linux egress only WARP uses broker route connector and closes its route first`() {
        WarpStartupRoutingScenarios.verifyLinuxEgressConnectorCleanup()
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `Telegram relay refuses a Linux egress peer without complete IPv4 routing`() {
        WarpStartupRoutingScenarios.verifyLinuxEgressIpv4Requirement()
    }

    @Test
    fun `startup future remains active after later runtime failure`() {
        val runtimeExit = CompletableFuture<Int>()
        val session = WarpStartupAttemptRecordingSession()
        val connection = DesktopWarpConnection(
            startupOutcomeProvider = { _, _ ->
                DesktopWarpConnection.StartupOutcome.Started(
                    session = session,
                    peerHandshakeConfirmed = true,
                    onExit = runtimeExit,
                )
            },
        )

        try {
            val attempt = connection.connect(startupAttemptProfile(), "Primary")

            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.Active,
                attempt.get(2, TimeUnit.SECONDS),
            )
            awaitStartupAttemptSnapshot(connection) {
                !it.operationPending &&
                    it.state == DesktopWarpConnection.State.ACTIVE_UNVERIFIED
            }
            runtimeExit.complete(1)
            awaitStartupAttemptSnapshot(connection) { it.state == DesktopWarpConnection.State.FAILED }

            assertEquals(DesktopWarpConnection.StartupAttemptResult.Active, attempt.getNow(null))
            assertFalse(connection.snapshot().peerHandshakeConfirmed)
        } finally {
            assertTrue(connection.stopAndClose())
        }
        assertEquals(1, session.closeCount.get())
    }

    @Test
    fun `successful startup future completes after the active snapshot is settled`() {
        val connection = DesktopWarpConnection(
            startupOutcomeProvider = { _, _ ->
                DesktopWarpConnection.StartupOutcome.Started(WarpStartupAttemptRecordingSession())
            },
        )

        try {
            val attempt = connection.connect(startupAttemptProfile(), "Primary")
            val snapshotAtCompletion = attempt.thenApply { connection.snapshot() }

            assertEquals(DesktopWarpConnection.StartupAttemptResult.Active, attempt.get(2, TimeUnit.SECONDS))
            val snapshot = snapshotAtCompletion.get(2, TimeUnit.SECONDS)
            assertEquals(DesktopWarpConnection.State.ACTIVE_UNVERIFIED, snapshot.state)
            assertFalse(snapshot.operationPending)
        } finally {
            assertTrue(connection.stopAndClose())
        }
    }

    @Test
    fun `WARP SOCKS endpoint is stopped before its route lease`() {
        WarpStartupRoutingScenarios.verifySocksStopsBeforeRouteLease()
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `Windows WARP SOCKS refuses without a verified WARP adapter`() {
        WarpStartupRoutingScenarios.verifyWindowsSocksRequiresVerifiedAdapter()
    }

    @Test
    fun `startup failure reports cleanup complete when no cleanup lease remains`() {
        val connection = DesktopWarpConnection(
            startupOutcomeProvider = { _, _ ->
                DesktopWarpConnection.StartupOutcome.Failed(IllegalStateException("startup failed"))
            },
        )

        try {
            val attempt = connection.connect(startupAttemptProfile(), "Primary")

            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.FailedCleanupComplete,
                attempt.get(2, TimeUnit.SECONDS),
            )
            awaitStartupAttemptSnapshot(connection) {
                !it.operationPending && it.state == DesktopWarpConnection.State.FAILED
            }
            assertEquals("startup failed", connection.snapshot().diagnosticFailure?.message)
            assertFalse(connection.snapshot().sessionPresent)
            assertTrue(connection.stopAndClose())
            assertEquals(connection.snapshot(), connection.observedState.value.snapshot)
            assertFalse(connection.observedState.value.snapshot.operationPending)
        } finally {
            connection.stopAndClose()
        }
    }

    @Test
    fun `close after disconnect is idempotent when failed startup left no session`() {
        val connection = DesktopWarpConnection(
            startupOutcomeProvider = { _, _ ->
                DesktopWarpConnection.StartupOutcome.Failed(IllegalStateException("startup failed"))
            },
        )

        assertEquals(
            DesktopWarpConnection.StartupAttemptResult.FailedCleanupComplete,
            connection.connect(startupAttemptProfile(), "Primary").get(2, TimeUnit.SECONDS),
        )
        awaitStartupAttemptSnapshot(connection) {
            !it.operationPending && it.state == DesktopWarpConnection.State.FAILED
        }

        try {
            connection.disconnect()
            awaitStartupAttemptSnapshot(connection) {
                !it.operationPending && it.state == DesktopWarpConnection.State.STOPPED
            }
            assertFalse(connection.snapshot().sessionPresent)
            assertTrue(connection.stopAndClose())
            assertEquals(connection.snapshot(), connection.observedState.value.snapshot)
            assertFalse(connection.observedState.value.snapshot.operationPending)
        } finally {
            assertTrue(connection.stopAndClose())
        }
    }

    @Test
    fun `clean WARP startup failure can be retried without restarting the desktop app`() {
        val attempts = AtomicInteger()
        val retrySession = WarpStartupAttemptRecordingSession()
        val connection = DesktopWarpConnection(
            startupOutcomeProvider = { _, _ ->
                if (attempts.incrementAndGet() == 1) {
                    DesktopWarpConnection.StartupOutcome.Failed(IllegalStateException("authorization timed out"))
                } else {
                    DesktopWarpConnection.StartupOutcome.Started(retrySession)
                }
            },
        )

        try {
            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.FailedCleanupComplete,
                connection.connect(startupAttemptProfile(), "Primary").get(2, TimeUnit.SECONDS),
            )
            awaitStartupAttemptSnapshot(connection) {
                !it.operationPending && it.state == DesktopWarpConnection.State.FAILED
            }
            assertFalse(connection.snapshot().sessionPresent)

            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.Active,
                connection.connect(startupAttemptProfile(), "Primary").get(2, TimeUnit.SECONDS),
            )
            assertEquals(2, attempts.get())
            assertEquals(null, connection.snapshot().errorMessage)
            assertTrue(connection.snapshot().diagnosticFailure == null)
        } finally {
            assertTrue(connection.stopAndClose())
        }
        assertEquals(1, retrySession.closeCount.get())
    }

    @Test
    fun `recoverable WARP failure clears only after cleanup completed`() {
        val connection = DesktopWarpConnection(
            startupOutcomeProvider = { _, _ ->
                DesktopWarpConnection.StartupOutcome.Failed(IllegalStateException("startup failed"))
            },
        )

        try {
            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.FailedCleanupComplete,
                connection.connect(startupAttemptProfile(), "Primary").get(2, TimeUnit.SECONDS),
            )
            awaitStartupAttemptSnapshot(connection) {
                !it.operationPending && it.state == DesktopWarpConnection.State.FAILED
            }
            assertFalse(connection.snapshot().sessionPresent)

            connection.clearRecoverableFailure()
            assertEquals(connection.snapshot(), connection.observedState.value.snapshot)
            assertFalse(connection.observedState.value.snapshot.operationPending)

            assertEquals(DesktopWarpConnection.State.STOPPED, connection.snapshot().state)
            assertEquals(null, connection.snapshot().errorMessage)
            assertEquals(null, connection.snapshot().diagnosticFailure)
        } finally {
            assertTrue(connection.stopAndClose())
        }
    }

    @Test
    fun `pending WARP cleanup cannot be cleared as a recoverable failure`() {
        val pendingCleanup = WarpStartupAttemptRecordingSession()
        val connection = DesktopWarpConnection(
            startupOutcomeProvider = { _, _ ->
                DesktopWarpConnection.StartupOutcome.Failed(
                    IllegalStateException("startup failed"),
                    pendingCleanup,
                )
            },
        )

        try {
            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.FailedCleanupLeasePending,
                connection.connect(startupAttemptProfile(), "Primary").get(2, TimeUnit.SECONDS),
            )
            awaitStartupAttemptSnapshot(connection) {
                !it.operationPending && it.state == DesktopWarpConnection.State.FAILED
            }
            assertTrue(connection.snapshot().sessionPresent)

            connection.clearRecoverableFailure()

            assertEquals(DesktopWarpConnection.State.FAILED, connection.snapshot().state)
            assertTrue(connection.snapshot().errorMessage.orEmpty().contains("очистить"))
            assertTrue(connection.stopAndClose())
            assertEquals(1, pendingCleanup.closeCount.get())
        } finally {
            connection.stopAndClose()
        }
    }

    @Test
    fun `foreign routing rule failure gives safe instructions without exposing helper details`() {
        val helperFailure = RouteConfigurationException(
            "A conflicting VPN route policy is active; disconnect the other VPN and retry. " +
                "Ozero left existing routes unchanged.",
        )
        val connection = DesktopWarpConnection(
            startupOutcomeProvider = { _, _ ->
                DesktopWarpConnection.StartupOutcome.Failed(helperFailure)
            },
        )

        try {
            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.FailedCleanupComplete,
                connection.connect(startupAttemptProfile(), "Primary").get(2, TimeUnit.SECONDS),
            )

            val snapshot = connection.snapshot()
            assertTrue(snapshot.errorMessage.orEmpty().contains("Отключите другой VPN и повторите подключение"))
            assertEquals(helperFailure.message, snapshot.diagnosticFailure?.message)
        } finally {
            assertTrue(connection.stopAndClose())
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `wrapped Linux handshake failure keeps its actionable presentation`() {
        val failure = LinuxHelperBrokerException(
            "The network helper could not complete the request",
            IllegalStateException("The WARP peer did not complete a handshake"),
        )
        val connection = DesktopWarpConnection(
            startupOutcomeProvider = { _, _ -> DesktopWarpConnection.StartupOutcome.Failed(failure) },
        )

        try {
            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.FailedCleanupComplete,
                connection.connect(startupAttemptProfile(), "Primary").get(2, TimeUnit.SECONDS),
            )

            val message = connection.snapshot().errorMessage.orEmpty()
            assertTrue(message.contains("peer не ответил на handshake"))
            assertFalse(message.contains("systemd-resolved"))
            assertEquals(failure, connection.snapshot().diagnosticFailure)
        } finally {
            assertTrue(connection.stopAndClose())
        }
    }

    @Test
    fun `cancel during startup closes the session and finishes stopped`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val session = WarpStartupAttemptRecordingSession()
        val connection = DesktopWarpConnection(
            startupOutcomeProvider = { _, _ ->
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                DesktopWarpConnection.StartupOutcome.Started(session, peerHandshakeConfirmed = false)
            },
        )

        try {
            val attempt = connection.connect(startupAttemptProfile(), "Primary")
            val snapshotAtCompletion = attempt.thenApply { connection.snapshot() }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertTrue(connection.cancelConnect())
            release.countDown()

            assertEquals(DesktopWarpConnection.StartupAttemptResult.Cancelled, attempt.get(5, TimeUnit.SECONDS))
            val snapshot = snapshotAtCompletion.get(2, TimeUnit.SECONDS)
            assertEquals(DesktopWarpConnection.State.STOPPED, snapshot.state)
            assertFalse(snapshot.operationPending)
            assertEquals(null, snapshot.errorMessage)
            assertEquals(null, snapshot.diagnosticFailure)
            assertEquals(1, session.closeCount.get())
        } finally {
            release.countDown()
            assertTrue(connection.stopAndClose())
        }
    }

    @Test
    fun `cancelled startup retains a lease when cancellation cleanup fails and disconnect retries it`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val closeAttempts = AtomicInteger()
        val closeFailure = IllegalStateException("private cancellation cleanup detail")
        val session = AutoCloseable {
            if (closeAttempts.incrementAndGet() == 1) throw closeFailure
        }
        val connection = DesktopWarpConnection(
            startupOutcomeProvider = { _, _ ->
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                DesktopWarpConnection.StartupOutcome.Started(session)
            },
        )

        try {
            val attempt = connection.connect(startupAttemptProfile(), "Primary")
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertTrue(connection.cancelConnect())
            release.countDown()

            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.FailedCleanupLeasePending,
                attempt.get(5, TimeUnit.SECONDS),
            )
            val pending = connection.snapshot()
            assertEquals(DesktopWarpConnection.State.FAILED, pending.state)
            assertFalse(pending.operationPending)
            assertTrue(pending.sessionPresent)
            assertEquals(closeFailure, pending.diagnosticFailure)
            assertFalse(pending.errorMessage.orEmpty().contains("private cancellation cleanup detail"))

            connection.disconnect()
            awaitStartupAttemptSnapshot(connection) {
                !it.operationPending && it.state == DesktopWarpConnection.State.STOPPED
            }
            assertEquals(2, closeAttempts.get())
            assertFalse(connection.snapshot().sessionPresent)
        } finally {
            release.countDown()
            assertTrue(connection.stopAndClose())
        }
    }

    @Test
    fun `already exited native session settles failure before startup future completes`() {
        val exited = CompletableFuture<Int>().apply { complete(1) }
        val connection = DesktopWarpConnection(
            startupOutcomeProvider = { _, _ ->
                DesktopWarpConnection.StartupOutcome.Started(
                    session = WarpStartupAttemptRecordingSession(),
                    onExit = exited,
                )
            },
        )

        try {
            val attempt = connection.connect(startupAttemptProfile(), "Primary")
            val snapshotAtCompletion = attempt.thenApply { connection.snapshot() }

            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.FailedCleanupLeasePending,
                attempt.get(2, TimeUnit.SECONDS),
            )
            val snapshot = snapshotAtCompletion.get(2, TimeUnit.SECONDS)
            assertEquals(DesktopWarpConnection.State.FAILED, snapshot.state)
            assertFalse(snapshot.operationPending)
        } finally {
            assertTrue(connection.stopAndClose())
        }
    }

    @Test
    fun `first connect cancellation still cancels an active WARP transport`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val session = WarpStartupAttemptRecordingSession()
        val connection = DesktopWarpConnection(
            startupOutcomeProvider = { _, _ ->
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                DesktopWarpConnection.StartupOutcome.Started(session, peerHandshakeConfirmed = false)
            },
        )

        try {
            val attempt = connection.connect(startupAttemptProfile(), "First connect")
            assertTrue(entered.await(5, TimeUnit.SECONDS))

            val cancelled = cancelWarpConnectAttempt(
                cancelFirstConnect = { true },
                cancelRegistration = { false },
                cancelConnection = connection::cancelConnect,
                cancelPolicyRuntime = { false },
            )
            release.countDown()

            assertTrue(cancelled)
            assertEquals(DesktopWarpConnection.StartupAttemptResult.Cancelled, attempt.get(5, TimeUnit.SECONDS))
            assertEquals(1, session.closeCount.get())
        } finally {
            release.countDown()
            assertTrue(connection.stopAndClose())
        }
    }

    @Test
    fun `cancel racing session publication agrees with the committed startup result`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val startRace = CountDownLatch(1)
        val session = WarpStartupAttemptRecordingSession()
        val cancelResult = AtomicReference<Boolean>()
        val connection = DesktopWarpConnection(
            startupOutcomeProvider = { _, _ ->
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                DesktopWarpConnection.StartupOutcome.Started(session)
            },
        )
        val attempt = connection.connect(startupAttemptProfile(), "Primary")
        val cancelThread = Thread {
            check(startRace.await(5, TimeUnit.SECONDS))
            cancelResult.set(connection.cancelConnect())
        }.apply { start() }

        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            startRace.countDown()
            release.countDown()
            cancelThread.join(5_000)
            assertFalse(cancelThread.isAlive)
            val result = attempt.get(5, TimeUnit.SECONDS)
            val snapshot = connection.snapshot()
            assertFalse(snapshot.operationPending)
            if (cancelResult.get() == true) {
                assertEquals(DesktopWarpConnection.StartupAttemptResult.Cancelled, result)
                assertEquals(DesktopWarpConnection.State.STOPPED, snapshot.state)
                assertEquals(1, session.closeCount.get())
            } else {
                assertEquals(DesktopWarpConnection.StartupAttemptResult.Active, result)
                assertEquals(DesktopWarpConnection.State.ACTIVE_UNVERIFIED, snapshot.state)
                assertEquals(0, session.closeCount.get())
            }
        } finally {
            release.countDown()
            cancelThread.join(1_000)
            assertTrue(connection.stopAndClose())
        }
    }

    @Test
    fun `startup failure reports pending cleanup until disconnect closes retained lease`() {
        val lease = WarpStartupAttemptRecordingSession()
        val connection = DesktopWarpConnection(
            startupOutcomeProvider = { _, _ ->
                DesktopWarpConnection.StartupOutcome.Failed(
                    failure = IllegalStateException("startup failed"),
                    pendingCleanup = lease,
                )
            },
        )

        try {
            val attempt = connection.connect(startupAttemptProfile(), "Primary")

            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.FailedCleanupLeasePending,
                attempt.get(2, TimeUnit.SECONDS),
            )
            awaitStartupAttemptSnapshot(connection) {
                !it.operationPending && it.state == DesktopWarpConnection.State.FAILED
            }
            connection.disconnect()
            awaitStartupAttemptSnapshot(connection) {
                !it.operationPending && it.state == DesktopWarpConnection.State.STOPPED
            }

            assertEquals(1, lease.closeCount.get())
            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.FailedCleanupLeasePending,
                attempt.getNow(null),
            )
        } finally {
            assertTrue(connection.stopAndClose())
        }
    }

    @Test
    fun `failed close retains the WARP lease and a later close can complete cleanup`() {
        val closeAttempts = AtomicInteger()
        val closeFailure = IllegalStateException("private helper cleanup detail")
        val connection = DesktopWarpConnection(
            startupOutcomeProvider = { _, _ ->
                DesktopWarpConnection.StartupOutcome.Started(
                    session = AutoCloseable {
                        if (closeAttempts.incrementAndGet() == 1) throw closeFailure
                    },
                )
            },
        )

        try {
            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.Active,
                connection.connect(startupAttemptProfile(), "Primary").get(2, TimeUnit.SECONDS),
            )
            assertFalse(connection.stopAndClose())
            val failedCleanup = connection.snapshot()
            assertEquals(DesktopWarpConnection.State.FAILED, failedCleanup.state)
            assertTrue(failedCleanup.sessionPresent)
            assertEquals(closeFailure, failedCleanup.diagnosticFailure)
            assertFalse(failedCleanup.errorMessage.orEmpty().contains("private helper cleanup detail"))

            assertTrue(connection.stopAndClose())
            val cleaned = connection.snapshot()
            assertEquals(DesktopWarpConnection.State.STOPPED, cleaned.state)
            assertFalse(cleaned.sessionPresent)
            assertEquals(2, closeAttempts.get())
        } finally {
            connection.stopAndClose()
        }
    }
}
