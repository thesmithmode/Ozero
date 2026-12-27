package ru.ozero.desktop.engines.warp

import java.io.IOException
import java.net.InetSocketAddress
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.singbox.PolicyTunTargetBridge
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import ru.ozero.desktop.vpn.linux.LinuxHelperReady
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionLease
import ru.ozero.desktop.vpn.linux.LinuxWarpSessionProvider
import ru.ozero.desktop.vpn.linux.LinuxWarpSessionStarting
import ru.ozero.desktop.vpn.routing.RoutePlan

class DesktopWarpConnectionRuntimeMatrixTest {
    @Test
    @EnabledOnOs(OS.LINUX)
    fun `close cancels an unfinished start before waiting and releases its unpublished lease`() {
        val entered = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val closes = AtomicInteger()
        val sawCancellation = AtomicBoolean()
        val lease = LinuxHelperSessionLease(
            "12345678-1234-4234-8234-123456789abc",
            LinuxHelperReady(ready = "READY"),
            CompletableFuture(),
        ) { closes.incrementAndGet() }
        val connection = DesktopWarpConnection(
            linuxWarpSessionProviderFactory = { token ->
                object : LinuxWarpSessionStarting {
                    override fun takePendingCleanupSession(): AutoCloseable? = null
                    override fun start(configIni: String, routePlan: RoutePlan, dnsServers: List<String>):
                        LinuxWarpSessionProvider.LinuxWarpSession {
                        entered.countDown()
                        check(cancelled.await(3, TimeUnit.SECONDS))
                        sawCancellation.set(token.get())
                        return LinuxWarpSessionProvider.LinuxWarpSession(lease)
                    }
                }
            },
            cancelLinuxStart = { cancelled.countDown() },
        )
        val stop = CompletableFuture<Boolean>()
        var caller: Thread? = null
        try {
            val attempt = connection.connect(profile(), "Closing")
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            caller = Thread { stop.complete(connection.stopAndClose()) }.apply {
                isDaemon = true
                start()
            }
            assertEquals(DesktopWarpConnection.StartupAttemptResult.Cancelled, attempt.get(3, TimeUnit.SECONDS))
            assertTrue(stop.get(3, TimeUnit.SECONDS))
            assertTrue(sawCancellation.get())
            assertEquals(1, closes.get())
            assertEquals(DesktopWarpConnection.State.STOPPED, connection.snapshot().state)
            assertFalse(connection.snapshot().sessionPresent)
            assertNull(connection.egressTarget())
            assertTrue(connection.stopAndClose())
            assertEquals(1, closes.get())
        } finally {
            cancelled.countDown()
            caller?.join(3_000)
            connection.stopAndClose()
        }
    }

    @Test
    fun `concurrent close waits for the same cleanup`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val closes = AtomicInteger()
        val session = AutoCloseable {
            closes.incrementAndGet()
            entered.countDown()
            check(release.await(3, TimeUnit.SECONDS))
        }
        val connection = DesktopWarpConnection(
            startupOutcomeProvider = { _, _ -> DesktopWarpConnection.StartupOutcome.Started(session) },
        )
        val first = CompletableFuture<Boolean>()
        val second = CompletableFuture<Boolean>()
        val callers = mutableListOf<Thread>()
        try {
            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.Active,
                connection.connect(profile(), "Concurrent close").get(2, TimeUnit.SECONDS),
            )
            callers += Thread { first.complete(connection.stopAndClose()) }.apply { start() }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            callers += Thread { second.complete(connection.stopAndClose()) }.apply { start() }
            assertThrows(TimeoutException::class.java) { second.get(100, TimeUnit.MILLISECONDS) }
            release.countDown()
            assertTrue(first.get(2, TimeUnit.SECONDS))
            assertTrue(second.get(2, TimeUnit.SECONDS))
            assertEquals(1, closes.get())
        } finally {
            release.countDown()
            callers.forEach { it.join(2_000) }
            connection.stopAndClose()
        }
    }

    @Test
    fun `already exited startup never reports active for either connection mode`() {
        for (egressOnly in listOf(false, true)) {
            val session = RecordingSession()
            val outcome = DesktopWarpConnection.StartupOutcome.Started(
                session = session,
                interfaceName = "ozero-warp0",
                upstreamHosts = listOf("198.51.100.1"),
                onExit = CompletableFuture.completedFuture(1),
            )
            DesktopWarpConnection(
                startupOutcomeProvider = { _, _ -> outcome },
                egressStartupOutcomeProvider = { _, _ -> outcome },
            ).use { connection ->
                val attempt = if (egressOnly) {
                    connection.connectEgressOnly(profile(), "Egress")
                } else {
                    connection.connect(profile(), "Full")
                }
                assertEquals(
                    DesktopWarpConnection.StartupAttemptResult.FailedCleanupLeasePending,
                    attempt.get(3, TimeUnit.SECONDS),
                )
                val snapshot = connection.snapshot()
                assertEquals(DesktopWarpConnection.State.FAILED, snapshot.state)
                assertTrue(snapshot.sessionPresent)
                assertNull(connection.egressTarget())
                assertFalse(connection.markVerified())
            }
            assertEquals(1, session.closeCalls.get())
        }
    }

    @Test
    fun `verification is accepted only for a settled active session and only once`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val session = RecordingSession()
        val connection = DesktopWarpConnection(
            startupOutcomeProvider = { _, _ ->
                entered.countDown()
                check(release.await(3, TimeUnit.SECONDS))
                DesktopWarpConnection.StartupOutcome.Started(session)
            },
        )

        try {
            assertFalse(connection.markVerified())
            val attempt = connection.connect(profile(), "Matrix")
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertFalse(connection.markVerified())
            release.countDown()

            assertEquals(DesktopWarpConnection.StartupAttemptResult.Active, attempt.get(3, TimeUnit.SECONDS))
            assertEquals(DesktopWarpConnection.State.ACTIVE_UNVERIFIED, connection.snapshot().state)
            assertTrue(connection.markVerified())
            assertFalse(connection.markVerified())
            assertEquals(DesktopWarpConnection.State.VERIFIED, connection.snapshot().state)
        } finally {
            release.countDown()
            assertTrue(connection.stopAndClose())
        }
        assertEquals(1, session.closeCalls.get())
    }

    @Test
    fun `egress target respects IPv6 preference and preserves handshake status`() {
        for (ipv6Enabled in listOf(false, true)) {
            val session = RecordingSession()
            val connection = DesktopWarpConnection(
                egressStartupOutcomeProvider = { _, _ ->
                    DesktopWarpConnection.StartupOutcome.Started(
                        session = session,
                        interfaceName = "ozero-warp0",
                        upstreamHosts = listOf("198.51.100.1"),
                        peerHandshakeConfirmed = true,
                    )
                },
            )
            connection.use {
                assertEquals(
                    DesktopWarpConnection.StartupAttemptResult.Active,
                    it.connectEgressOnly(profile(), "Egress", ipv6Enabled = ipv6Enabled).get(3, TimeUnit.SECONDS),
                )
                val target = checkNotNull(it.egressTarget())
                assertEquals(
                    if (ipv6Enabled) listOf("10.64.0.2/32", "fd00::2/128") else listOf("10.64.0.2/32"),
                    target.addresses,
                )
                assertTrue(target.peerHandshakeConfirmed)
                assertTrue(it.snapshot().peerHandshakeConfirmed)
            }
            assertEquals(1, session.closeCalls.get())
        }
    }

    @Test
    fun `ordinary WARP bridge receives exact native exit and remains owned until policy stops`() {
        val exit = CompletableFuture<Int>()
        val session = RecordingSession()
        val connection = DesktopWarpConnection(
            egressStartupOutcomeProvider = { _, _ ->
                DesktopWarpConnection.StartupOutcome.Started(
                    session = session,
                    interfaceName = "ozero-warp0",
                    upstreamHosts = listOf("198.51.100.1"),
                    onExit = exit,
                )
            },
        )
        connection.use {
            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.Active,
                it.connectEgressOnly(profile(), "Egress").get(3, TimeUnit.SECONDS),
            )
            val target = checkNotNull(it.egressTarget())
            assertSame(exit, target.exitSignal)
            val bridge = PolicyTunTargetBridge.fromWarp("warp", target, AutoCloseable { it.closeEgressSession() }, {
                it.snapshot().state in
                    setOf(DesktopWarpConnection.State.ACTIVE_UNVERIFIED, DesktopWarpConnection.State.VERIFIED)
            })
            assertFalse(bridge.isExited())
            assertSame(exit, bridge.exitSignal())
            exit.complete(17)
            assertTrue(bridge.isExited())
            assertEquals(17, bridge.exitSignal()?.toCompletableFuture()?.get(2, TimeUnit.SECONDS))
            assertEquals(0, session.closeCalls.get())
            bridge.close()
            assertEquals(1, session.closeCalls.get())
        }
    }

    @Test
    fun `invalid egress metadata rolls back the started session`() {
        for ((interfaceName, upstreamHosts) in listOf(
            "tun0" to listOf("198.51.100.1"),
            "ozero-warp0" to emptyList(),
        )) {
            val session = RecordingSession()
            val connection = DesktopWarpConnection(
                egressStartupOutcomeProvider = { _, _ ->
                    DesktopWarpConnection.StartupOutcome.Started(
                        session = session,
                        interfaceName = interfaceName,
                        upstreamHosts = upstreamHosts,
                    )
                },
            )
            connection.use {
                assertEquals(
                    DesktopWarpConnection.StartupAttemptResult.FailedCleanupComplete,
                    it.connectEgressOnly(profile(), "Egress").get(3, TimeUnit.SECONDS),
                )
                assertEquals(DesktopWarpConnection.State.STOPPED, it.snapshot().state)
                assertFalse(it.snapshot().sessionPresent)
                assertNull(it.egressTarget())
            }
            assertEquals(1, session.closeCalls.get())
        }
    }

    @Test
    fun `egress startup without interface identity rolls back published session`() {
        val session = RecordingSession()
        val connection = DesktopWarpConnection(
            egressStartupOutcomeProvider = { _, _ -> DesktopWarpConnection.StartupOutcome.Started(session) },
        )

        try {
            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.FailedCleanupComplete,
                connection.connectEgressOnly(profile(), "Egress").get(3, TimeUnit.SECONDS),
            )
            val snapshot = connection.snapshot()
            assertEquals(DesktopWarpConnection.State.STOPPED, snapshot.state)
            assertFalse(snapshot.operationPending)
            assertFalse(snapshot.sessionPresent)
            assertNull(snapshot.activeProfileName)
            assertTrue(snapshot.diagnosticFailure?.message.orEmpty().contains("interface identity"))
        } finally {
            assertTrue(connection.stopAndClose())
        }
        assertEquals(1, session.closeCalls.get())
    }

    @Test
    fun `interrupted synchronous close restores caller interrupt and allows cleanup retry`() {
        val closeEntered = CountDownLatch(1)
        val releaseClose = CountDownLatch(1)
        val closeCompleted = CountDownLatch(1)
        val closeResult = AtomicBoolean(true)
        val callerInterrupted = AtomicBoolean(false)
        val session = AutoCloseable {
            closeEntered.countDown()
            try {
                check(releaseClose.await(3, TimeUnit.SECONDS))
            } finally {
                closeCompleted.countDown()
            }
        }
        val connection = DesktopWarpConnection(
            startupOutcomeProvider = { _, _ -> DesktopWarpConnection.StartupOutcome.Started(session) },
        )
        var caller: Thread? = null

        try {
            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.Active,
                connection.connect(profile(), "Interrupt close").get(2, TimeUnit.SECONDS),
            )
            caller = Thread {
                closeResult.set(connection.stopAndClose())
                callerInterrupted.set(Thread.currentThread().isInterrupted)
            }.apply { start() }

            assertTrue(closeEntered.await(2, TimeUnit.SECONDS))
            caller.interrupt()
            caller.join(2_000)
            assertFalse(caller.isAlive)
            assertFalse(closeResult.get())
            assertTrue(callerInterrupted.get())

            releaseClose.countDown()
            assertTrue(closeCompleted.await(2, TimeUnit.SECONDS))
            assertTrue(connection.stopAndClose())
            assertEquals(DesktopWarpConnection.State.STOPPED, connection.snapshot().state)
            assertFalse(connection.snapshot().sessionPresent)
        } finally {
            releaseClose.countDown()
            caller?.join(1_000)
            connection.stopAndClose()
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `runtime exit retains a failed relay cleanup before releasing its parent lease`() {
        val exit = CompletableFuture<Int>()
        val cleanup = mutableListOf<String>()
        val retryAllowed = AtomicBoolean()
        val cleanupAttempted = AtomicBoolean()
        val lease = LinuxHelperSessionLease(
            "12345678-1234-4234-8234-123456789abc",
            LinuxHelperReady(ready = "READY"),
            CompletableFuture(),
        ) { cleanup += "parent" }
        val connector = object : WarpTargetSocketConnector {
            override fun connect(target: InetSocketAddress, timeoutMillis: Int): WarpTargetSocketConnection =
                error("no upstream expected")

            override fun close() {
                cleanupAttempted.set(true)
                if (!retryAllowed.get()) throw IOException("retry relay cleanup")
                cleanup += "relay"
            }
        }
        val connection = DesktopWarpConnection(
            egressStartupOutcomeProvider = { _, _ ->
                DesktopWarpConnection.StartupOutcome.Started(
                    session = LinuxWarpSessionProvider.LinuxWarpSession(lease),
                    interfaceName = "ozero-warp0",
                    upstreamHosts = listOf("198.51.100.1"),
                    onExit = exit,
                )
            },
            linuxScopedConnectorFactory = { _, _ -> connector },
        )
        connection.use {
            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.Active,
                it.connectEgressOnly(profile(), "Egress").get(3, TimeUnit.SECONDS),
            )
            it.createRoutedSocksConfig("{}")
            exit.complete(1)

            val failed = it.snapshot()
            assertEquals(DesktopWarpConnection.State.FAILED, failed.state)
            assertTrue(failed.errorMessage.orEmpty().contains("SOCKS relay could not be stopped"))
            assertTrue(failed.sessionPresent)
            assertTrue(cleanupAttempted.get())
            assertTrue(cleanup.isEmpty())
            assertThrows(IllegalStateException::class.java) { connection.createRoutedSocksConfig("{}") }
            retryAllowed.set(true)
            it.closeEgressSession()
            it.closeEgressSession()
            assertEquals(listOf("relay", "parent"), cleanup)
            assertFalse(it.snapshot().sessionPresent)
        }
    }

    @Test
    fun `unpublished egress session that fails rollback remains available for retry`() {
        val attempts = AtomicInteger()
        val cancellationAccepted = AtomicBoolean(true)
        lateinit var connection: DesktopWarpConnection
        val session = AutoCloseable {
            if (attempts.incrementAndGet() == 1) {
                cancellationAccepted.set(connection.cancelConnect())
                throw IOException("cleanup failed")
            }
        }
        connection = DesktopWarpConnection(
            egressStartupOutcomeProvider = { _, _ -> DesktopWarpConnection.StartupOutcome.Started(session) },
        )
        connection.use {
            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.FailedCleanupLeasePending,
                it.connectEgressOnly(profile(), "Egress").get(3, TimeUnit.SECONDS),
            )
            assertTrue(it.snapshot().sessionPresent)
            assertFalse(cancellationAccepted.get())
            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.NotStarted,
                it.connectEgressOnly(profile(), "Retry").get(3, TimeUnit.SECONDS),
            )
            it.closeEgressSession()
            assertFalse(it.snapshot().sessionPresent)
            assertEquals(2, attempts.get())
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `disconnect during helper exit keeps ownership until relay and parent are released`() {
        val exit = CompletableFuture<Int>()
        val relayStopping = CountDownLatch(1)
        val continueStop = CountDownLatch(1)
        val parentReleased = CountDownLatch(1)
        val lease = LinuxHelperSessionLease(
            "12345678-1234-4234-8234-123456789abc",
            LinuxHelperReady(ready = "READY"),
            CompletableFuture(),
        ) { parentReleased.countDown() }
        val connector = object : WarpTargetSocketConnector {
            override fun connect(target: InetSocketAddress, timeoutMillis: Int): WarpTargetSocketConnection =
                error("No upstream expected")

            override fun close() {
                relayStopping.countDown()
                check(continueStop.await(5, TimeUnit.SECONDS))
            }
        }
        val connection = DesktopWarpConnection(
            egressStartupOutcomeProvider = { _, _ ->
                DesktopWarpConnection.StartupOutcome.Started(
                    session = LinuxWarpSessionProvider.LinuxWarpSession(lease),
                    interfaceName = "ozero-warp0",
                    upstreamHosts = listOf("198.51.100.1"),
                    onExit = exit,
                )
            },
            linuxScopedConnectorFactory = { _, _ -> connector },
        )
        connection.use {
            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.Active,
                it.connectEgressOnly(profile(), "Egress").get(3, TimeUnit.SECONDS),
            )
            it.createRoutedSocksConfig("{}")
            val exited = CompletableFuture.runAsync { exit.complete(1) }
            try {
                assertTrue(relayStopping.await(3, TimeUnit.SECONDS))
                it.disconnect()
                assertEquals(DesktopWarpConnection.State.STOPPING, it.snapshot().state)
                assertTrue(it.snapshot().sessionPresent)
                assertEquals(1L, parentReleased.count)
                assertThrows(IllegalStateException::class.java) { connection.closeEgressSession() }
            } finally {
                continueStop.countDown()
            }
            exited.get(3, TimeUnit.SECONDS)
            assertTrue(parentReleased.await(3, TimeUnit.SECONDS))
            assertTrue(it.stopAndClose())
            val stopped = it.snapshot()
            assertEquals(DesktopWarpConnection.State.STOPPED, stopped.state)
            assertNull(stopped.errorMessage)
            assertNull(stopped.diagnosticFailure)
            assertFalse(stopped.sessionPresent)
        }
    }

    @Test
    fun `exception before session acquisition leaves no cleanup and allows immediate retry`() {
        val attempts = AtomicInteger()
        val failure = IOException("private startup detail")
        val session = RecordingSession()
        DesktopWarpConnection(
            startupOutcomeProvider = { _, _ ->
                if (attempts.incrementAndGet() == 1) throw failure
                DesktopWarpConnection.StartupOutcome.Started(session)
            },
        ).use { connection ->
            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.FailedCleanupComplete,
                connection.connect(profile(), "First").get(3, TimeUnit.SECONDS),
            )
            val snapshot = connection.snapshot()
            assertEquals(DesktopWarpConnection.State.STOPPED, snapshot.state)
            assertFalse(snapshot.operationPending)
            assertFalse(snapshot.sessionPresent)
            assertNull(snapshot.activeProfileName)
            assertEquals(failure, snapshot.diagnosticFailure)
            assertFalse(snapshot.errorMessage.orEmpty().contains("private startup detail"))
            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.Active,
                connection.connect(profile(), "Retry").get(3, TimeUnit.SECONDS),
            )
            assertNull(connection.snapshot().diagnosticFailure)
        }
        assertEquals(1, session.closeCalls.get())
    }

    private fun profile(): DesktopWarpProfile = when (
        val parsed = DesktopWarpProfile.parse(
            """
            [Interface]
            PrivateKey = ${Base64.getEncoder().encodeToString(ByteArray(32) { 1 })}
            Address = 10.64.0.2/32, fd00::2/128
            DNS = 1.1.1.1
            MTU = 1280

            [Peer]
            PublicKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
            AllowedIPs = 0.0.0.0/0, ::/0
            Endpoint = 198.51.100.1:2408
            PersistentKeepalive = 25
            """.trimIndent(),
        )
    ) {
        is DesktopWarpProfileResult.Parsed -> parsed.profile
        else -> error("Test WARP profile must parse")
    }

    private class RecordingSession : AutoCloseable {
        val closeCalls = AtomicInteger()

        override fun close() {
            closeCalls.incrementAndGet()
        }
    }
}
