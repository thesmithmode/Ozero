package ru.ozero.desktop.vpn.windows.service

import com.sun.jna.Memory
import com.sun.jna.Pointer
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.vpn.routing.RouteConfigurator
import ru.ozero.desktop.vpn.routing.RoutePlan

@Timeout(30)
class WindowsNetworkServiceStartupRecoveryFailureTest {
    @TempDir
    lateinit var temp: Path

    @Test
    fun `persistent failure stops after the final attempt without another delay`() {
        var attempts = 0
        var delays = 0
        val failures = mutableListOf<Throwable>()
        val failure = IllegalStateException("cleanup failed")

        val thrown = assertThrows(IllegalStateException::class.java) {
            WindowsNetworkServiceStartupRecovery(maxAttempts = 3, retryDelay = { delays++ }).recover(
                recover = {
                    attempts++
                    throw failure
                },
                onFailure = { failures += it },
            )
        }

        assertSame(failure, thrown)
        assertEquals(3, attempts)
        assertEquals(2, delays)
        assertEquals(listOf(failure, failure, failure), failures)
    }

    @Test
    fun `interruption during recovery is propagated without retry or failure notification`() {
        val interrupted = InterruptedException("cancelled")
        var delays = 0
        var reports = 0

        val thrown = assertThrows(InterruptedException::class.java) {
            WindowsNetworkServiceStartupRecovery(retryDelay = { delays++ }).recover(
                recover = { throw interrupted },
                onFailure = { reports++ },
            )
        }

        assertSame(interrupted, thrown)
        assertEquals(0, delays)
        assertEquals(0, reports)
    }

    @Test
    fun `failed startup reports stopped with an error and preserves the network journal`() {
        val journal = WindowsNetworkServiceJournal(temp)
        val plan = RoutePlan(
            interfaceName = RoutePlan.FPTN_WINDOWS_INTERFACE,
            fwmark = null,
            tunnelRoutes = listOf("0.0.0.0/0"),
            bypassRoutes = listOf("198.51.100.8/32"),
        )
        journal.persistPending(UUID.randomUUID(), "S-1-5-21-1-2-3-1001", plan)
        val leases = WindowsNetworkLeaseService(
            configurator = object : RouteConfigurator {
                override fun activate(plan: RoutePlan): AutoCloseable = error("not used")
            },
            journal = journal,
        )
        val statuses = mutableListOf<List<Int>>()
        val native = RecordingNative(statuses)
        val host = WindowsNetworkServiceHost.WinApi(native).apply { statusHandle = Pointer(1) }
        var attempts = 0
        var delays = 0
        var accepted = false

        host.runServiceLoop(
            leases = leases,
            journal = journal,
            recoverHev = {},
            recoverWarp = {},
            recoverNetwork = {
                attempts++
                error("network restoration failed")
            },
            acceptClient = {
                accepted = true
                error("Unexpected client acceptance")
            },
            retryDelay = { check(++delays <= 5) { "Too many retries" } },
        )

        assertEquals(4, attempts)
        assertEquals(3, delays)
        assertFalse(accepted)
        assertEquals(listOf(listOf(1, 0, 1064, 0)), statuses)
        assertTrue(Files.exists(temp.resolve("network-lease.bin")))
    }

    @Test
    fun `interrupted retry reports aborted startup and preserves interruption`() {
        val journal = WindowsNetworkServiceJournal(temp)
        val leases = WindowsNetworkLeaseService(
            configurator = object : RouteConfigurator {
                override fun activate(plan: RoutePlan): AutoCloseable = error("not used")
            },
            journal = journal,
        )
        val statuses = mutableListOf<List<Int>>()
        val native = RecordingNative(statuses)
        val host = WindowsNetworkServiceHost.WinApi(native).apply { statusHandle = Pointer(1) }
        var accepted = false
        try {
            host.runServiceLoop(
                leases = leases,
                journal = journal,
                recoverHev = {},
                recoverWarp = {},
                recoverNetwork = { error("network restoration failed") },
                acceptClient = {
                    accepted = true
                    error("Unexpected client acceptance")
                },
                retryDelay = { throw InterruptedException("cancelled") },
            )
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
        assertFalse(accepted)
        assertEquals(listOf(listOf(1, 0, 995, 0)), statuses)
    }

    private class RecordingNative(private val statuses: MutableList<List<Int>>) : WindowsNetworkServiceNativeCalls {
        override fun advapiInt(name: String, arguments: Array<out Any?>): Int {
            assertEquals("SetServiceStatus", name)
            check(statuses.size < 5) { "Too many service status transitions" }
            val status = arguments[1] as Memory
            statuses += listOf(status.getInt(4), status.getInt(8), status.getInt(12), status.getInt(24))
            return 1
        }

        override fun kernelInt(name: String, arguments: Array<out Any?>): Int = error("not used")
        override fun kernelPointer(name: String, arguments: Array<out Any?>): Pointer? = error("not used")
        override fun advapiPointer(name: String, arguments: Array<out Any?>): Pointer? = error("not used")
        override fun wtsInt(name: String, arguments: Array<out Any?>): Int = error("not used")
        override fun lastError(): Int = error("not used")
    }
}
