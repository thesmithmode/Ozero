package ru.ozero.desktop.vpn.linux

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
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBrokerTest.FakeBrokerProcess

class LinuxHelperBeforeReadyExitTest {
    @Test
    fun `authorized helper exit and stdout EOF both leave no lease to recover`() {
        for (exitFirst in listOf(true, false)) {
            val process = FakeBrokerProcess(sendReady = false, shutdownExitCode = 17)
            val recoveries = AtomicInteger()
            val mayOwnLeases = CompletableFuture<Boolean>()
            val client = LinuxHelperSessionBrokerClient(
                launchBroker = { process },
                expectedUid = {
                    // Called by the reader while validating the authorized frame.
                    if (exitFirst) process.signalExitBeforeStdoutEof() else process.closeStdout()
                    1000L
                },
                startupTimeoutMillis = 2_000,
                authorizationTimeoutMillis = 2_000,
                shutdownTimeoutMillis = 1_000,
                recoverOrphanedLease = { _, _ -> recoveries.incrementAndGet() },
                onBrokerFailure = { mayOwnLeases.complete(it) },
            )
            try {
                client.use {
                    val id = UUID.randomUUID().toString()
                    val failure = assertThrows(LinuxHelperBrokerException::class.java) {
                        client.start(id, JSONObject().put("mode", "warp")) { recoveries.incrementAndGet() }
                    }
                    assertTrue(failure.helperDidNotRun)
                    assertTrue(failure.message.orEmpty().contains(if (exitFirst) "status 17" else "closed its output"))
                    assertFalse(mayOwnLeases.get(2, TimeUnit.SECONDS))
                    client.stop(id)
                    assertEquals(0, recoveries.get())
                    assertEquals(0, process.requestCount.get())
                    assertFalse(process.isAlive)
                }
            } finally {
                process.destroy()
            }
        }
    }
}
