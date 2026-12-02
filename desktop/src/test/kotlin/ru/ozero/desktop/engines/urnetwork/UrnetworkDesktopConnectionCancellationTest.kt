package ru.ozero.desktop.engines.urnetwork

import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class UrnetworkDesktopConnectionCancellationTest {
    @Test
    fun `cancel during startup returns stopped without surfacing startup failure`() {
        val directory = Files.createTempDirectory("ozero-urnetwork-cancel-test-")
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val adapter = UrnetworkDesktopHostAdapter(directory, "test")
        val connection = UrnetworkDesktopConnection(adapter) {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            throw IllegalStateException("startup ended after cancel")
        }

        try {
            val attempt = CompletableFuture.supplyAsync { connection.connect(termsAccepted = true) }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertTrue(connection.cancelConnect())
            release.countDown()

            assertEquals(UrnetworkDesktopConnection.ConnectResult.CANCELLED, attempt.get(5, TimeUnit.SECONDS))
            val snapshot = connection.snapshot()
            assertEquals(UrnetworkDesktopConnection.State.STOPPED, snapshot.state)
            assertEquals(null, snapshot.failure)
            assertEquals(null, snapshot.diagnosticFailure)
            assertTrue(connection.startupCleanupComplete())
        } finally {
            release.countDown()
            assertTrue(connection.stopAndClose())
            directory.toFile().deleteRecursively()
        }
    }
}
