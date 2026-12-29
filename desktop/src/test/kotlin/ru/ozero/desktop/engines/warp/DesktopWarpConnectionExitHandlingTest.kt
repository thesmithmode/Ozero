package ru.ozero.desktop.engines.warp

import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.windows.service.WindowsNetworkBrokerClient.WindowsWarpBrokerSession

class DesktopWarpConnectionExitHandlingTest {
    @Test
    fun `late Windows health failure after normal disconnect cannot invalidate a replacement`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val first = RecordingSession()
        val replacement = RecordingSession()
        val executor = Executors.newSingleThreadScheduledExecutor()
        val sessions = ArrayDeque(
            listOf(
                WindowsWarpBrokerSession("old", first) {
                    entered.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                    error("stale Windows pipe")
                },
                WindowsWarpBrokerSession("new", replacement),
            ),
        )
        val connection = DesktopWarpConnection(
            trafficExecutor = executor,
            startupOutcomeProvider = { _, _ -> DesktopWarpConnection.StartupOutcome.Started(sessions.removeFirst()) },
        )
        try {
            connection.connect(profile(), "Old").get(5, TimeUnit.SECONDS)
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            connection.closeEgressSession()
            assertEquals(DesktopWarpConnection.State.STOPPED, connection.snapshot().state)
            assertNull(connection.snapshot().diagnosticFailure)
            connection.connect(profile(), "New").get(5, TimeUnit.SECONDS)
            release.countDown()
            executor.submit {}.get(5, TimeUnit.SECONDS)
            assertEquals(DesktopWarpConnection.State.ACTIVE_UNVERIFIED, connection.snapshot().state)
            assertEquals("New", connection.snapshot().activeProfileName)
            assertEquals(1, first.closeCalls.get())
            assertEquals(0, replacement.closeCalls.get())
        } finally {
            release.countDown()
            assertTrue(connection.stopAndClose())
        }
        assertEquals(1, replacement.closeCalls.get())
    }

    @Test
    fun `helper exit before publication retains cleanup without restarting traffic sampling`() {
        val session = RecordingSession()
        val failure = IllegalStateException("helper exited after READY")
        val exit = CompletableFuture.failedFuture<Int>(failure)
        var outcome: () -> DesktopWarpConnection.StartupOutcome = {
            DesktopWarpConnection.StartupOutcome.Started(
                session = session,
                interfaceName = "ozero-test",
                peerHandshakeConfirmed = true,
                onExit = exit,
            )
        }
        DesktopWarpConnection(startupOutcomeProvider = { _, _ ->
            outcome()
        }).use { connection ->

            val attempt = connection.connect(profile(), "Primary").get(5, TimeUnit.SECONDS)
            val snapshot = connection.snapshot()
            assertEquals(DesktopWarpConnection.State.FAILED, snapshot.state)
            assertEquals(DesktopWarpConnection.StartupAttemptResult.FailedCleanupLeasePending, attempt)
            val monitorField = DesktopWarpConnection::class.java.getDeclaredField("trafficMonitor")
                .apply { isAccessible = true }
            val monitor = monitorField.get(connection)
            val task = DesktopWarpTrafficMonitor::class.java.getDeclaredField("trafficTask")
                .apply { isAccessible = true }
            assertNull(task.get(monitor))
            assertEquals(failure, snapshot.diagnosticFailure)
            assertFalse(snapshot.operationPending)
            assertFalse(snapshot.peerHandshakeConfirmed)
            assertFalse(connection.markVerified())
            assertTrue(snapshot.sessionPresent)
            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.NotStarted,
                connection.connect(profile(), "Retry").get(1, TimeUnit.SECONDS),
            )
            connection.disconnect()
            awaitSnapshot(connection) { !it.operationPending && it.state == DesktopWarpConnection.State.STOPPED }
            assertEquals(1, session.closeCalls.get())

            outcome = { DesktopWarpConnection.StartupOutcome.Started(session = RecordingSession()) }
            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.Active,
                connection.connect(profile(), "Retry").get(5, TimeUnit.SECONDS),
            )
        }
    }

    @Test
    fun `zero exit is still unexpected and retains the session until disconnect`() {
        val exit = CompletableFuture<Int>()
        val session = RecordingSession()
        val connection = DesktopWarpConnection(startupOutcomeProvider = { _, _ ->
            DesktopWarpConnection.StartupOutcome.Started(
                session = session,
                peerHandshakeConfirmed = true,
                onExit = exit,
            )
        })

        try {
            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.Active,
                connection.connect(profile(), "Primary").get(5, TimeUnit.SECONDS),
            )
            assertTrue(connection.markVerified())

            exit.complete(0)

            awaitSnapshot(connection) {
                it.state == DesktopWarpConnection.State.FAILED && it.errorMessage != null
            }
            val snapshot = connection.snapshot()
            assertTrue(snapshot.errorMessage.orEmpty().contains("helper stopped unexpectedly"))
            assertFalse(snapshot.peerHandshakeConfirmed)
            assertTrue(snapshot.sessionPresent)
            assertTrue(snapshot.diagnosticFailure?.message.orEmpty().contains("helper stopped unexpectedly"))

            connection.disconnect()
            awaitSnapshot(connection) { !it.operationPending && it.state == DesktopWarpConnection.State.STOPPED }
            assertFalse(connection.snapshot().sessionPresent)
            assertEquals(1, session.closeCalls.get())
        } finally {
            assertTrue(connection.stopAndClose())
        }
    }

    @Test
    fun `exceptional exit retains lease and rejects reconnect until disconnect`() {
        val exit = CompletableFuture<Int>()
        val firstSession = RecordingSession()
        val retrySession = RecordingSession()
        val attempts = AtomicInteger()
        val connection = DesktopWarpConnection(
            startupOutcomeProvider = { _, _ ->
                if (attempts.incrementAndGet() == 1) {
                    DesktopWarpConnection.StartupOutcome.Started(session = firstSession, onExit = exit)
                } else {
                    DesktopWarpConnection.StartupOutcome.Started(session = retrySession)
                }
            },
        )
        val processFailure = IllegalStateException("synthetic WARP process failure")

        try {
            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.Active,
                connection.connect(profile(), "Primary").get(5, TimeUnit.SECONDS),
            )
            exit.completeExceptionally(processFailure)

            awaitSnapshot(connection) {
                it.state == DesktopWarpConnection.State.FAILED && it.errorMessage != null
            }
            val failedSnapshot = connection.snapshot()
            assertTrue(failedSnapshot.errorMessage.orEmpty().contains("runtime exited unexpectedly"))
            assertTrue(failedSnapshot.sessionPresent)
            assertTrue(failedSnapshot.diagnosticFailure != null)
            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.NotStarted,
                connection.connect(profile(), "Retry").get(1, TimeUnit.SECONDS),
            )
            assertEquals(1, attempts.get())
            assertEquals(0, firstSession.closeCalls.get())

            connection.disconnect()
            awaitSnapshot(connection) { !it.operationPending && it.state == DesktopWarpConnection.State.STOPPED }
            assertEquals(1, firstSession.closeCalls.get())

            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.Active,
                connection.connect(profile(), "Retry").get(5, TimeUnit.SECONDS),
            )
            assertEquals(2, attempts.get())
            assertEquals("Retry", connection.snapshot().activeProfileName)
        } finally {
            assertTrue(connection.stopAndClose())
        }
        assertEquals(1, retrySession.closeCalls.get())
    }

    @Test
    fun `late exit from an earlier session generation does not fail the replacement`() {
        val firstExit = CompletableFuture<Int>()
        val secondExit = CompletableFuture<Int>()
        val firstSession = RecordingSession()
        val secondSession = RecordingSession()
        val attempts = AtomicInteger()
        val connection = DesktopWarpConnection(
            startupOutcomeProvider = { _, _ ->
                if (attempts.incrementAndGet() == 1) {
                    DesktopWarpConnection.StartupOutcome.Started(session = firstSession, onExit = firstExit)
                } else {
                    DesktopWarpConnection.StartupOutcome.Started(session = secondSession, onExit = secondExit)
                }
            },
        )

        try {
            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.Active,
                connection.connect(profile(), "First").get(5, TimeUnit.SECONDS),
            )
            connection.disconnect()
            awaitSnapshot(connection) { !it.operationPending && it.state == DesktopWarpConnection.State.STOPPED }

            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.Active,
                connection.connect(profile(), "Second").get(5, TimeUnit.SECONDS),
            )
            firstExit.complete(1)

            val replacementSnapshot = connection.snapshot()
            assertEquals(DesktopWarpConnection.State.ACTIVE_UNVERIFIED, replacementSnapshot.state)
            assertEquals("Second", replacementSnapshot.activeProfileName)
            assertTrue(replacementSnapshot.sessionPresent)
            assertEquals(1, firstSession.closeCalls.get())
            assertEquals(0, secondSession.closeCalls.get())

            secondExit.complete(1)
            awaitSnapshot(connection) {
                it.state == DesktopWarpConnection.State.FAILED && it.errorMessage != null
            }
            connection.disconnect()
            awaitSnapshot(connection) { !it.operationPending && it.state == DesktopWarpConnection.State.STOPPED }
        } finally {
            assertTrue(connection.stopAndClose())
        }
        assertEquals(1, secondSession.closeCalls.get())
    }

    @Test
    fun `startup decorator rejects a session and preserves its lease through a failed close`() {
        val attempts = AtomicInteger()
        val stopFailure = IllegalStateException("cleanup failed")
        val validationFailure = IllegalStateException("invalid adapter")
        val session = AutoCloseable {
            if (attempts.incrementAndGet() == 1) throw stopFailure
        }
        val original = profile()
        val connection = DesktopWarpConnection(
            startupOutcomeProvider = { _, _ -> DesktopWarpConnection.StartupOutcome.Started(session) },
            startupOutcomeDecorator = { selected, bypass, outcome ->
                check(selected === original && bypass)
                val started = outcome as DesktopWarpConnection.StartupOutcome.Started
                DesktopWarpConnection.StartupOutcome.Failed(validationFailure, started.session)
            },
        )

        connection.use {
            val attempt = it.connect(original, "Primary", bypassLan = true).get(5, TimeUnit.SECONDS)
            assertEquals(DesktopWarpConnection.StartupAttemptResult.FailedCleanupLeasePending, attempt)
            assertEquals(validationFailure, it.snapshot().diagnosticFailure)
            assertTrue(it.snapshot().sessionPresent)
            val failed = assertThrows(IllegalStateException::class.java) { it.closeEgressSession() }
            assertEquals(stopFailure, failed.cause)
            it.clearRecoverableFailure()
            assertEquals(DesktopWarpConnection.State.FAILED, it.snapshot().state)
            assertTrue(it.snapshot().sessionPresent)
            it.closeEgressSession()
            it.closeEgressSession()
            assertEquals(2, attempts.get())
            assertEquals(DesktopWarpConnection.State.STOPPED, it.snapshot().state)
            assertFalse(it.snapshot().sessionPresent)
        }
    }

    @Test
    fun `missing helper exit status is treated as an unexpected runtime exit`() {
        val exit = CompletableFuture<Int>()
        val session = RecordingSession()
        DesktopWarpConnection(startupOutcomeProvider = { _, _ ->
            DesktopWarpConnection.StartupOutcome.Started(session, onExit = exit)
        }).use { connection ->
            connection.connect(profile(), "Primary").get(3, TimeUnit.SECONDS)
            exit.complete(null)
            val snapshot = connection.snapshot()
            assertEquals(DesktopWarpConnection.State.FAILED, snapshot.state)
            assertTrue(snapshot.errorMessage.orEmpty().contains("runtime exited unexpectedly"))
            assertTrue(snapshot.sessionPresent)
            assertEquals(0, session.closeCalls.get())
        }
        assertEquals(1, session.closeCalls.get())
    }

    private fun profile() = (
        DesktopWarpProfile.parse(
            """
            [Interface]
            PrivateKey = ${java.util.Base64.getEncoder().encodeToString(ByteArray(32) { 1 })}
            Address = 10.64.0.2/32, fd00::2/128
            DNS = 1.1.1.1
            MTU = 1280

            [Peer]
            PublicKey = ${java.util.Base64.getEncoder().encodeToString(ByteArray(32) { 2 })}
            AllowedIPs = 0.0.0.0/0, ::/0
            Endpoint = 198.51.100.1:2408
            PersistentKeepalive = 25
            """.trimIndent(),
        ) as DesktopWarpProfileResult.Parsed
        ).profile

    private fun awaitSnapshot(
        connection: DesktopWarpConnection,
        predicate: (DesktopWarpConnection.Snapshot) -> Boolean,
    ) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (System.nanoTime() < deadline) {
            if (predicate(connection.snapshot())) return
            Thread.sleep(10)
        }
        assertFalse(true, "Timed out waiting for WARP snapshot: ${connection.snapshot()}")
    }

    private class RecordingSession : AutoCloseable {
        val closeCalls = AtomicInteger()

        override fun close() {
            closeCalls.incrementAndGet()
        }
    }
}
