package ru.ozero.desktop.engines.byedpi

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.enginesingbox.RoutedProbeCancellation

internal class DesktopByeDpiSiteProbeFailureTest {
    @Test
    fun `empty chunked response must include its final trailer terminator`() {
        val head = "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n"
        assertEquals(200, response(head + "0\r\n\r\n"))
        assertEquals(200, response(head + "0;ext=value\r\nX-Lab: ok\r\n\r\n"))
        for (body in listOf("0\r\n", "0\r\nX-Lab: ok\r\n", "0\r\ninvalid\r\n\r\n", "G\r\n")) {
            assertThrows(IOException::class.java) { response(head + body) }
        }
        val longTrailer = "X-Lab: " + "x".repeat(3_000) + "\r\n"
        assertThrows(IOException::class.java) { response(head + "0\r\n" + longTrailer.repeat(6) + "\r\n") }
    }

    @Test
    fun `body sample and header framing remain bounded even with a dishonest peer`() {
        val plain = "HTTP/1.1 200 OK\r\n"
        assertEquals(200, response(plain + "Content-Length: 0\r\n\r\n"))
        assertEquals(200, response(plain + "Content-Length: 1\r\nContent-Length: 1\r\n\r\nx"))
        assertEquals(205, response("HTTP/1.1 205 Reset Content\r\n\r\n"))
        assertEquals(200, response(plain + "\r\nx"))
        assertEquals(200, response(plain + "Content-Length: 1000000\r\n\r\n" + "x".repeat(8192)))
        val chunked = plain + "Transfer-Encoding: chunked\r\n\r\n"
        assertEquals(200, response(chunked + "10000\r\n" + "x".repeat(8192)))
        for (bad in listOf(
            plain + "\r\n",
            plain + "Content-Length: NaN\r\n\r\n",
            plain + "Transfer-Encoding: gzip\r\n\r\n",
            plain + "Transfer-Encoding: chunked\r\nTransfer-Encoding: chunked\r\n\r\n",
            plain + "x".repeat(4096) + "\r\n\r\n",
            "HTTP/1.1 200 OK\rX",
            "HTTP/1.1 200 OK\n\n",
            plain + "Content-Length: 0\u0000\r\n\r\n",
        )) {
            assertThrows(IOException::class.java) { response(bad) }
        }
    }

    @Test
    fun `numeric request consumes only valid SOCKS replies including IPv6 and domain bind values`() {
        val success = byteArrayOf(5, 0, 5, 0, 0)
        val output = ByteArrayOutputStream()
        for (reply in listOf(
            success + byteArrayOf(1, 127, 0, 0, 1, 0, 0),
            success + byteArrayOf(4) + ByteArray(16) + byteArrayOf(0, 0),
            success + byteArrayOf(3, 3) + "lab".toByteArray() + byteArrayOf(0, 0),
        )) {
            output.reset()
            socket(reply, output).use { connectNumericSocks(it, TARGET, 443) }
            assertArrayEquals(
                byteArrayOf(5, 1, 0, 5, 1, 0, 1) + TARGET.address + byteArrayOf(1, 187.toByte()),
                output.toByteArray(),
            )
        }
        for (bad in listOf(
            byteArrayOf(4, 0),
            byteArrayOf(5, 2),
            byteArrayOf(5, 0, 4, 0, 0),
            byteArrayOf(5, 0, 5, 1, 0),
            byteArrayOf(5, 0, 5, 0, 1),
            success + byteArrayOf(2),
            success + byteArrayOf(4, 1),
            success + byteArrayOf(3, 4, 1),
        )) {
            socket(bad, ByteArrayOutputStream()).use { connection ->
                assertThrows(IOException::class.java) { connectNumericSocks(connection, TARGET, 443) }
            }
        }
    }

    @Test
    fun `failed local DNS and invalid coordinates never allocate a proxy socket`() {
        val deadlines = Executors.newSingleThreadScheduledExecutor()
        try {
            val probe = DesktopByeDpiSiteProbe(deadlines, createSocket = { error("Unexpected socket allocation") })
            val cancellation = RoutedProbeCancellation()
            val missing = probe.check("probe.example", null, 1080, 1_000, cancellation)
            assertEquals(DesktopByeDpiProbeFailure.DNS, missing.failure)
            assertFalse(missing.successful)
            assertThrows(IllegalArgumentException::class.java) {
                probe.check("invalid name", TARGET, 1080, 1_000, cancellation)
            }
            assertThrows(IllegalArgumentException::class.java) {
                probe.check("probe.example", TARGET, 0, 1_000, cancellation)
            }
            assertThrows(IllegalArgumentException::class.java) {
                probe.check("probe.example", TARGET, 1080, 0, cancellation)
            }
        } finally {
            deadlines.shutdownNow()
        }
    }

    @Test
    fun `stalled real SOCKS peer times out and cancellation closes the next owned socket`() {
        val peers = Executors.newSingleThreadExecutor()
        val calls = Executors.newSingleThreadExecutor()
        val deadlines = Executors.newSingleThreadScheduledExecutor()
        try {
            ServerSocket(0, 4, LOOPBACK).use { listener ->
                listener.soTimeout = 5_000
                val probe = DesktopByeDpiSiteProbe(deadlines)
                val first = peers.submit<Int> { awaitClosedGreeting(listener, CountDownLatch(0)) }
                val timedOut = probe.check(
                    "probe.example", TARGET, listener.localPort, 1_000, RoutedProbeCancellation()
                )
                assertEquals(DesktopByeDpiProbeFailure.TIMEOUT, timedOut.failure)
                assertEquals(-1, first.get(5, TimeUnit.SECONDS))

                val entered = CountDownLatch(1)
                val second = peers.submit<Int> { awaitClosedGreeting(listener, entered) }
                val cancellation = RoutedProbeCancellation()
                val running = calls.submit<DesktopByeDpiSiteResult> {
                    probe.check("probe.example", TARGET, listener.localPort, 30_000, cancellation)
                }
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                cancellation.cancel()
                val cancelled = running.get(5, TimeUnit.SECONDS)
                assertFalse(cancelled.successful)
                assertEquals(DesktopByeDpiProbeFailure.CONNECTION, cancelled.failure)
                assertEquals(-1, second.get(5, TimeUnit.SECONDS))
            }
        } finally {
            calls.shutdownNow()
            peers.shutdownNow()
            deadlines.shutdownNow()
        }
    }

    private fun awaitClosedGreeting(listener: ServerSocket, entered: CountDownLatch): Int =
        listener.accept().use { connection ->
            connection.soTimeout = 5_000
            val input = DataInputStream(connection.getInputStream())
            assertArrayEquals(byteArrayOf(5, 1, 0), ByteArray(3).also(input::readFully))
            entered.countDown()
            input.read()
        }

    private fun response(value: String): Int = readHttpsResponse(DataInputStream(value.byteInputStream()))

    private fun socket(reply: ByteArray, output: ByteArrayOutputStream): Socket = object : Socket() {
        override fun getInputStream() = ByteArrayInputStream(reply)
        override fun getOutputStream() = output
    }

    private companion object {
        val LOOPBACK: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        val TARGET = InetAddress.getByAddress(byteArrayOf(1, 2, 3, 4)) as Inet4Address
    }
}
