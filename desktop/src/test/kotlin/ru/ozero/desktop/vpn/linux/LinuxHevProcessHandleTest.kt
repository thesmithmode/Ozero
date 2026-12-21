package ru.ozero.desktop.vpn.linux

import java.io.IOException
import java.lang.reflect.Constructor
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.forwarder.HevProcessHandle

class LinuxHevProcessHandleTest {
    @Test
    fun `real Linux process leaves response reader free during proxy cleanup`() {
        val reader = Executors.newSingleThreadExecutor()
        val exit = CompletableFuture<Int>()
        val process = processHandle(exit)
        val cleaned = CompletableFuture<Unit>()
        try {
            process.observeExit {
                try {
                    reader.submit {}.get(2, TimeUnit.SECONDS)
                    cleaned.complete(Unit)
                } catch (error: Throwable) {
                    cleaned.completeExceptionally(error)
                }
            }
            reader.submit { exit.complete(17) }.get(2, TimeUnit.SECONDS)
            cleaned.get(2, TimeUnit.SECONDS)
            assertSame(exit, process.onExit)
        } finally {
            reader.shutdownNow()
        }
    }

    @Test
    fun `process handle exposes the helper exit signal and reports live timeout`() {
        val exit = CompletableFuture<Int>()
        val process = processHandle(exit)

        assertSame(exit, process.onExit)
        assertTrue(process.isAlive())
        assertFalse(process.awaitExit(0))
        assertTrue(process.isAlive())
        assertNull(process.exitCodeOrNull())
    }

    @Test
    fun `completed process handle reports a normal exit code`() {
        val exit = CompletableFuture.completedFuture(17)
        val process = processHandle(exit)

        assertFalse(process.isAlive())
        assertTrue(process.awaitExit(0))
        assertEquals(17, process.exitCodeOrNull())
    }

    @Test
    fun `exceptional process completion counts as exited without inventing an exit code`() {
        val exit = CompletableFuture<Int>()
        exit.completeExceptionally(IllegalStateException("helper disappeared"))
        val process = processHandle(exit)

        assertFalse(process.isAlive())
        assertTrue(process.awaitExit(0))
        assertNull(process.exitCodeOrNull())
    }

    @Test
    fun `negative exit wait durations are rejected`() {
        val process = processHandle(CompletableFuture())

        assertThrows(IllegalArgumentException::class.java) { process.awaitExit(-1) }
    }

    @Test
    fun `interrupted wait restores the thread interrupt flag`() {
        val process = processHandle(CompletableFuture())
        try {
            Thread.currentThread().interrupt()

            val failure = assertThrows(IllegalStateException::class.java) {
                process.awaitExit(TimeUnit.SECONDS.toMillis(1))
            }

            assertEquals("Interrupted while waiting for the Linux HEV lease", failure.message)
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun `close is idempotent after the helper lease stops`() {
        var stopCalls = 0
        val process = processHandle(CompletableFuture(), stop = { stopCalls++ })

        process.close()
        process.close()

        assertEquals(1, stopCalls)
    }

    @Test
    fun `failed close can retry and restores interruption from the broker`() {
        var stopCalls = 0
        val process = processHandle(CompletableFuture()) {
            stopCalls++
            if (stopCalls == 1) {
                throw LinuxHelperBrokerException("stop interrupted", InterruptedException("interrupted"))
            }
        }

        try {
            val failure = assertThrows(IOException::class.java) { process.close() }

            assertEquals("Could not stop the Linux HEV helper lease", failure.message)
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }

        process.close()
        process.close()

        assertEquals(2, stopCalls)
    }

    private fun processHandle(
        exit: CompletableFuture<Int>,
        stop: (Long) -> Unit = {},
    ): HevProcessHandle {
        val lease = LinuxHelperSessionLease(
            leaseId = "12345678-1234-4234-8234-123456789abc",
            ready = LinuxHelperReady(ready = "READY"),
            exitSignal = exit,
            stopAction = stop,
        )
        val type = Class.forName("ru.ozero.desktop.vpn.linux.LinuxHevPrivilegedProvider\$LinuxHevProcessHandle")
        val constructor: Constructor<*> = type.getDeclaredConstructor(LinuxHelperSessionLease::class.java)
        constructor.isAccessible = true
        return constructor.newInstance(lease) as HevProcessHandle
    }
}
