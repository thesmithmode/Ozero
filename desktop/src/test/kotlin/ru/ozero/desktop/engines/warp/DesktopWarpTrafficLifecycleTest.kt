package ru.ozero.desktop.engines.warp

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.engines.warp.DesktopWarpConnection.StartupAttemptResult
import ru.ozero.desktop.engines.warp.DesktopWarpConnection.StartupOutcome
import ru.ozero.desktop.engines.warp.DesktopWarpConnection.State

class DesktopWarpTrafficLifecycleTest {
    @TempDir
    lateinit var net: Path

    @Test
    fun `only changed complete samples from the current session publish traffic`() {
        val scheduler = ManualScheduler()
        val exit = CompletableFuture<Int>()
        var attempts = 0
        val connection = DesktopWarpConnection(
            startupOutcomeProvider = { _, _ ->
                attempts++
                StartupOutcome.Started(
                    session = AutoCloseable {},
                    interfaceName = "ozero123456789",
                    onExit = if (attempts == 1) exit else null,
                )
            },
            trafficSampler = DesktopWarpTrafficSampler(net),
            trafficExecutor = scheduler,
        )
        connection.use {
            assertEquals(StartupAttemptResult.Active, it.connect(profile, "First").get(3, TimeUnit.SECONDS))
            val first = scheduler.commands.single()
            val active = it.observedState.value
            first.run()
            assertEquals(active, it.observedState.value)
            writeCounters(13, 27)
            first.run()
            val sampled = it.observedState.value
            assertEquals(active.version + 1, sampled.version)
            assertEquals(13L, sampled.snapshot.receivedBytes)
            assertEquals(27L, sampled.snapshot.sentBytes)
            first.run()
            assertEquals(sampled, it.observedState.value)

            assertTrue(it.markVerified())
            writeCounters(13, 41)
            first.run()
            assertEquals(41L, it.snapshot().sentBytes)
            assertEquals(State.VERIFIED, it.snapshot().state)
            exit.complete(1)
            assertTrue(scheduler.tasks.single().isCancelled)
            assertNull(it.snapshot().receivedBytes)
            assertNull(it.snapshot().sentBytes)
            val failed = it.observedState.value
            first.run()
            assertEquals(failed, it.observedState.value)

            it.closeEgressSession()
            assertEquals(StartupAttemptResult.Active, it.connect(profile, "Next").get(3, TimeUnit.SECONDS))
            first.run()
            assertNull(it.snapshot().receivedBytes)
            scheduler.commands.last().run()
            assertEquals(13L, it.snapshot().receivedBytes)
        }
        assertTrue(scheduler.tasks.all { it.isCancelled })
        assertTrue(scheduler.isShutdown)
    }

    @Test
    fun `sampling and verification cannot publish during startup commit`() {
        writeCounters(23, 45)
        lateinit var connection: DesktopWarpConnection
        val scheduler = ManualScheduler { command ->
            val committing = connection.snapshot()
            assertTrue(committing.operationPending)
            assertEquals(State.ACTIVE_UNVERIFIED, committing.state)
            assertFalse(connection.markVerified())
            assertFalse(connection.cancelConnect())
            assertThrows(IllegalStateException::class.java) { connection.createTelegramWssEngineConfig("{}") }
            assertEquals(StartupAttemptResult.NotStarted, connection.connect(profile, "Duplicate").get())
            assertThrows(IllegalStateException::class.java) { connection.closeEgressSession() }
            command.run()
            assertEquals(committing, connection.snapshot())
        }
        connection = DesktopWarpConnection(
            startupOutcomeProvider = { _, _ -> StartupOutcome.Started(AutoCloseable {}, "ozero123456789") },
            trafficSampler = DesktopWarpTrafficSampler(net),
            trafficExecutor = scheduler,
        )
        connection.use {
            assertEquals(StartupAttemptResult.Active, it.connect(profile, "Primary").get(3, TimeUnit.SECONDS))
            assertTrue(it.markVerified())
            scheduler.commands.single().run()
            assertEquals(23L, it.snapshot().receivedBytes)
        }
    }

    @Test
    fun `cancellation before a failed startup is published cleans up its pending lease before retry`() {
        var attempts = 0
        var cleanups = 0
        lateinit var connection: DesktopWarpConnection
        connection = DesktopWarpConnection(
            startupOutcomeProvider = { _, _ ->
                if (++attempts == 1) {
                    check(connection.cancelConnect())
                    StartupOutcome.Failed(IOException("cancelled startup"), AutoCloseable { cleanups++ })
                } else {
                    StartupOutcome.Started(AutoCloseable { cleanups++ })
                }
            },
        )
        connection.use {
            assertEquals(StartupAttemptResult.Cancelled, it.connect(profile, "First").get(3, TimeUnit.SECONDS))
            assertEquals(State.STOPPED, it.snapshot().state)
            assertNull(it.snapshot().diagnosticFailure)
            assertFalse(it.snapshot().sessionPresent)
            assertEquals(1, cleanups)
            assertEquals(StartupAttemptResult.Active, it.connect(profile, "Next").get(3, TimeUnit.SECONDS))
        }
        assertEquals(2, cleanups)
        assertEquals(StartupAttemptResult.NotStarted, connection.connect(profile, "Closed").get(3, TimeUnit.SECONDS))
    }

    @Test
    fun `sampling startup rejection retains egress ownership until rollback finishes`() {
        val rejected = RejectedExecutionException("scheduler unavailable")
        val scheduler = ManualScheduler { throw rejected }
        lateinit var connection: DesktopWarpConnection
        var observedRollback = false
        val session = AutoCloseable {
            val rollingBack = connection.snapshot()
            assertTrue(rollingBack.operationPending)
            assertTrue(rollingBack.sessionPresent)
            assertTrue(checkNotNull(connection.egressTarget()).ready)
            assertThrows(IllegalStateException::class.java) { connection.closeEgressSession() }
            assertThrows(IllegalStateException::class.java) { connection.createTelegramWssEngineConfig("{}") }
            observedRollback = true
        }
        connection = DesktopWarpConnection(
            egressStartupOutcomeProvider = { _, _ ->
                StartupOutcome.Started(session, "ozero123456789", upstreamHosts = listOf("198.51.100.1"))
            },
            trafficExecutor = scheduler,
        )
        connection.use {
            val outcome = it.connectEgressOnly(profile, "Egress").get(3, TimeUnit.SECONDS)
            assertEquals(StartupAttemptResult.FailedCleanupComplete, outcome)
            assertTrue(observedRollback)
            val stopped = it.snapshot()
            assertEquals(State.STOPPED, stopped.state)
            assertEquals(rejected, stopped.diagnosticFailure)
            assertFalse(stopped.sessionPresent)
            assertFalse(stopped.operationPending)
            assertNull(it.egressTarget())
            assertTrue(scheduler.tasks.isEmpty())
        }
    }

    @Test
    fun `final shutdown rejects reentrant egress cleanup without closing the session twice`() {
        lateinit var connection: DesktopWarpConnection
        var closes = 0
        val session = AutoCloseable {
            closes++
            assertThrows(IllegalStateException::class.java) { connection.closeEgressSession() }
        }
        connection = DesktopWarpConnection(
            egressStartupOutcomeProvider = { _, _ ->
                StartupOutcome.Started(session, "ozero123456789", upstreamHosts = listOf("198.51.100.1"))
            },
            trafficExecutor = ManualScheduler(),
        )
        connection.use {
            assertEquals(StartupAttemptResult.Active, it.connectEgressOnly(profile, "Egress").get(3, TimeUnit.SECONDS))
            assertTrue(it.stopAndClose())
            assertEquals(1, closes)
            assertNull(it.egressTarget())
            assertFalse(it.snapshot().sessionPresent)
        }
    }

    private fun writeCounters(received: Long, sent: Long) {
        val statistics = Files.createDirectories(net.resolve("ozero123456789/statistics"))
        Files.writeString(statistics.resolve("rx_bytes"), received.toString())
        Files.writeString(statistics.resolve("tx_bytes"), sent.toString())
    }

    private class ManualScheduler(
        private val onSchedule: (Runnable) -> Unit = {},
    ) : ScheduledThreadPoolExecutor(1) {
        val commands = mutableListOf<Runnable>()
        val tasks = mutableListOf<ScheduledFuture<*>>()

        override fun scheduleAtFixedRate(
            command: Runnable,
            initialDelay: Long,
            period: Long,
            unit: TimeUnit,
        ): ScheduledFuture<*> {
            commands += command
            onSchedule(command)
            return super.scheduleAtFixedRate(command, 1, 1, TimeUnit.DAYS).also { tasks += it }
        }
    }

    private val profile = (
        DesktopWarpProfile.parse(
            """
            [Interface]
            PrivateKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
            Address = 10.64.0.2/32, fd00::2/128
            [Peer]
            PublicKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
            AllowedIPs = 0.0.0.0/0, ::/0
            Endpoint = 198.51.100.1:2408
            """.trimIndent(),
        ) as DesktopWarpProfileResult.Parsed
        ).profile
}
