package ru.ozero.desktop.vpn.core

import java.io.IOException
import java.net.BindException
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap

/** A child process binds its own port, so a freed ephemeral port can be taken first; retry only that race. */
internal object DesktopLoopbackPorts {
    private const val LOOPBACK = "127.0.0.1"
    const val DEFAULT_ATTEMPTS = 3
    private val startingPorts = ConcurrentHashMap.newKeySet<Int>()

    fun allocate(): Int {
        // The OS selects a TCP port without consulting the UDP bind table.
        repeat(DEFAULT_ATTEMPTS - 1) {
            try {
                return probeLoopback(0)
            } catch (_: BindException) {
                checkInterrupted()
            }
        }
        return probeLoopback(0)
    }

    private fun probeLoopback(port: Int): Int = ServerSocket().use { tcp ->
        val address = InetAddress.getByName(LOOPBACK)
        tcp.reuseAddress = false
        tcp.bind(InetSocketAddress(address, port), 1)
        DatagramSocket(null).use { udp ->
            udp.reuseAddress = false
            udp.bind(InetSocketAddress(address, tcp.localPort))
            tcp.localPort
        }
    }

    fun isTaken(port: Int): Boolean = try {
        probeLoopback(port)
        false
    } catch (_: IOException) {
        true
    }

    private fun checkInterrupted() {
        if (Thread.currentThread().isInterrupted) {
            throw InterruptedException("Interrupted while selecting a loopback port")
        }
    }

    fun <T> withFreshPort(
        attempts: Int = DEFAULT_ATTEMPTS,
        allocate: () -> Int = ::allocate,
        isTaken: (Int) -> Boolean = ::isTaken,
        start: (Int) -> T,
    ): T {
        require(attempts > 0) { "At least one port attempt is required" }
        var attempt = 1
        while (true) {
            checkInterrupted()
            val port = allocate()
            checkInterrupted()
            if (!startingPorts.add(port)) {
                check(attempt < attempts) { "No unreserved loopback port available" }
                attempt++
                continue
            }
            try {
                return start(port)
            } catch (interrupted: InterruptedException) {
                throw interrupted
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                requireRetryablePortCollision(failure, attempt < attempts, port, isTaken)
            } finally {
                startingPorts.remove(port)
            }
            attempt++
        }
    }

    private fun requireRetryablePortCollision(
        failure: Exception,
        attemptsLeft: Boolean,
        port: Int,
        isTaken: (Int) -> Boolean,
    ) {
        if (!attemptsLeft || Thread.currentThread().isInterrupted) throw failure
        if (!isTaken(port) || Thread.currentThread().isInterrupted) throw failure
    }
}
