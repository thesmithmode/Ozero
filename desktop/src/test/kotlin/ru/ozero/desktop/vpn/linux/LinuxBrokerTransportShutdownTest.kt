package ru.ozero.desktop.vpn.linux

import java.io.IOException
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBrokerTest.FakeBrokerProcess

@Timeout(20)
class LinuxBrokerTransportShutdownTest {
    private enum class Outcome { SIGNAL_ERROR, INTERRUPTED_WAIT, INCOMPLETE }

    private class ControlledProcess(val outcome: Outcome) : Process() {
        val broker = FakeBrokerProcess(stayAliveOnClose = true)
        val signals = AtomicInteger()

        override fun getInputStream() = broker.inputStream
        override fun getOutputStream() = broker.outputStream
        override fun getErrorStream() = broker.errorStream
        override fun waitFor() = broker.waitFor()
        override fun exitValue() = broker.exitValue()
        override fun onExit(): CompletableFuture<Process> = broker.onExit().thenApply { this }

        override fun destroy() {
            signals.incrementAndGet()
            if (outcome == Outcome.SIGNAL_ERROR) throw IOException("signal unavailable")
        }

        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
            if (!broker.isAlive) return true
            return when (outcome) {
                Outcome.INTERRUPTED_WAIT -> throw InterruptedException("interrupted cleanup")
                Outcome.INCOMPLETE -> false
                else -> broker.waitFor(timeout, unit)
            }
        }
    }

    @Test
    fun failedRequestWriteRetainsItsOwnDiagnosticAndReportsEveryTerminationFailureOnce() {
        val cases = mapOf(
            Outcome.SIGNAL_ERROR to "could not be signaled",
            Outcome.INTERRUPTED_WAIT to "cleanup was interrupted",
            Outcome.INCOMPLETE to "cleanup did not finish",
        )
        cases.forEach { (outcome, reason) ->
            val process = ControlledProcess(outcome)
            val diagnostic = CompletableFuture<Throwable>()
            val recovered = mutableListOf<String>()
            val client = LinuxHelperSessionBrokerClient(
                launchBroker = { process },
                expectedUid = { 1000L },
                shutdownTimeoutMillis = 2000,
                diagnosticLogger = { message, failure ->
                    if (reason in message) diagnostic.complete(failure)
                },
                recoverOrphanedLease = { id, _ -> recovered += id },
            )
            val id = UUID.randomUUID().toString()
            try {
                val lease = client.start(id, JSONObject().put("mode", "hev"))
                process.broker.closeStdin()
                lease.stop(3000)
                val failure = diagnostic.get(5, TimeUnit.SECONDS)
                assertTrue(lease.exitSignal.isCompletedExceptionally)
                when (outcome) {
                    Outcome.SIGNAL_ERROR -> assertEquals("signal unavailable", failure.message)
                    Outcome.INTERRUPTED_WAIT -> assertTrue(failure.cause is InterruptedException)
                    Outcome.INCOMPLETE -> assertTrue(failure.message.orEmpty().contains("still running"))
                }
                assertTrue(process.broker.isAlive)
                assertFalse(Thread.currentThread().isInterrupted)
                lease.close()
                assertEquals(listOf(id), recovered)
                assertEquals(1, process.broker.requestCount.get())
            } finally {
                process.broker.destroy()
                client.close()
            }
            assertEquals(1, process.signals.get())
        }
    }

    @Test
    fun interruptedShutdownPreservesInterruptAndSignalsLeaseFailureWithoutForceKillingHelper() {
        val process = ControlledProcess(Outcome.INTERRUPTED_WAIT)
        val client = LinuxHelperSessionBrokerClient(
            launchBroker = { process },
            expectedUid = { 1000L },
            diagnosticLogger = { _, _ -> },
        )
        try {
            val lease = client.start(UUID.randomUUID().toString(), JSONObject().put("mode", "hev"))
            val failure = assertThrows(LinuxHelperBrokerException::class.java) { client.close() }
            assertTrue(Thread.currentThread().isInterrupted)
            assertTrue(failure.message.orEmpty().contains("remains alive"))
            assertTrue(lease.exitSignal.isCompletedExceptionally)
            assertTrue(process.broker.isAlive)
            assertEquals(0, process.signals.get())
        } finally {
            Thread.interrupted()
            process.broker.destroy()
            client.close()
        }
    }
}
