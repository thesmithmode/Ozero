package ru.ozero.desktop.vpn.linux

import java.util.concurrent.CompletableFuture
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class LinuxHelperSessionLeaseTest {
    @Test
    fun `close delegates the default timeout once and makes repeated close idempotent`() {
        val timeouts = mutableListOf<Long>()
        val lease = lease { timeouts += it }

        lease.close()
        lease.stop(timeoutMillis = 1)

        assertEquals(listOf(60_000L), timeouts)
    }

    @Test
    fun `failed stop can be retried and is marked complete only after success`() {
        val timeouts = mutableListOf<Long>()
        var failNextStop = true
        val lease = lease {
            timeouts += it
            if (failNextStop) {
                failNextStop = false
                error("temporary helper stop failure")
            }
        }

        assertThrows(IllegalStateException::class.java) { lease.stop(timeoutMillis = 500) }
        lease.stop(timeoutMillis = 700)
        lease.close()

        assertEquals(listOf(500L, 700L), timeouts)
    }

    private fun lease(stop: (Long) -> Unit) = LinuxHelperSessionLease(
        leaseId = "00000000-0000-0000-0000-000000000001",
        ready = LinuxHelperReady(ready = "READY"),
        exitSignal = CompletableFuture(),
        stopAction = stop,
    )
}
