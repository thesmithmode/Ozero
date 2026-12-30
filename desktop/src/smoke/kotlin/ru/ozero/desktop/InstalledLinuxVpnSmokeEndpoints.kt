package ru.ozero.desktop

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ProtocolException
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

internal class ControlledSocksUpstream(
    private val destination: String,
    private val destinationPort: Int,
    private val marker: String,
    private val cycles: Int,
    private val ipv6Destination: String? = null,
    private val clientTimeoutMillis: Int = 10_000,
    private val reportProgress: (String) -> Unit = {},
) : AutoCloseable {
    private val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
    private val closedServer = AtomicBoolean(false)
    private val requests = CompletableFuture<Unit>()
    private val httpRequestsRemaining = AtomicInteger(cycles)
    private val ipv6RequestsRemaining = AtomicInteger(if (ipv6Destination == null) 0 else cycles)
    private val dnsRequestsRemaining = AtomicInteger(cycles)
    private val responsesRemaining = AtomicInteger(cycles * (if (ipv6Destination == null) 2 else 3))
    private val activeClients = ConcurrentHashMap.newKeySet<Socket>()
    private val worker = Thread(::serveRequests, "ozero-installed-vpn-smoke-endpoint").apply {
        isDaemon = true
        start()
    }

    val port: Int = server.localPort

    fun awaitRequests() {
        requests.get(10, TimeUnit.SECONDS)
    }

    private fun serveRequests() {
        try {
            server.soTimeout = 90_000
            while (
                httpRequestsRemaining.get() > 0 ||
                ipv6RequestsRemaining.get() > 0 ||
                dnsRequestsRemaining.get() > 0
            ) {
                val client = server.accept()
                activeClients.add(client)
                // HEV may open an idle SOCKS session before forwarding the first routed packet.
                Thread({ serveOneRequest(client) }, "ozero-installed-vpn-smoke-client").apply {
                    isDaemon = true
                    start()
                }
            }
        } catch (failure: Throwable) {
            if (!closedServer.get()) requests.completeExceptionally(failure)
        }
    }

    private fun serveOneRequest(client: Socket) {
        try {
            report("client-accepted")
            client.soTimeout = clientTimeoutMillis
            val input = client.getInputStream()
            val output = client.getOutputStream()
            negotiateNoAuth(input, output)
            val connect = readConnectDestination(input, output) ?: return
            val hostBytes = connect.hostBytes
            val port = connect.port
            if (port == InstalledDnsProbe.PORT) {
                check(hostBytes.contentEquals(numericAddressBytes(destination))) {
                    "The installed VPN routed an unexpected DNS destination through the controlled upstream"
                }
                check(dnsRequestsRemaining.getAndDecrement() > 0) {
                    "The installed VPN issued an unexpected DNS request"
                }
            } else {
                reserveHttpRequest(hostBytes, port)
            }
            report("socks-connect-destination-verified")
            output.write(byteArrayOf(5, 0, 0, 1, 127, 0, 0, 1, 0, 0))
            output.flush()
            report("socks-connect-reply-sent")
            report("socks-connect-accepted")
            if (port == InstalledDnsProbe.PORT) {
                check(readExact(input, InstalledDnsProbe.query.size).contentEquals(InstalledDnsProbe.query)) {
                    "The expected DNS query did not reach the tunnel upstream"
                }
                output.write(InstalledDnsProbe.response)
                output.flush()
                report("dns-response-sent")
            } else {
                val httpRequest = readHttpHeaders(input)
                report("http-request-received")
                check(
                    httpRequest.startsWith("GET /ozero-vpn-smoke HTTP/1.1\r\n") &&
                        "\r\nHost: ozero.test\r\n" in httpRequest,
                ) {
                    "The expected marker request did not reach the controlled SOCKS upstream"
                }
                val body = marker.toByteArray(StandardCharsets.US_ASCII)
                output.write(
                    ("HTTP/1.1 200 OK\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n")
                        .toByteArray(StandardCharsets.US_ASCII),
                )
                output.write(body)
                output.flush()
                report("http-response-sent")
            }
            // A reserved request may still be waiting for its payload on another connection.
            if (responsesRemaining.decrementAndGet() == 0) requests.complete(Unit)
        } catch (failure: Throwable) {
            val failureType = failure.javaClass.simpleName
                .takeIf { it.matches(Regex("[A-Za-z0-9]{1,64}")) }
                ?: "Unknown"
            report("client-failed-$failureType")
            requests.completeExceptionally(failure)
        } finally {
            activeClients.remove(client)
            runCatching(client::close)
        }
    }

    private fun negotiateNoAuth(input: InputStream, output: OutputStream) {
        val greeting = readExact(input, 2)
        check(greeting[0].toInt() == 5 && greeting[1].toInt() in 1..8) {
            "sing-box did not use the controlled SOCKS upstream"
        }
        val methods = readExact(input, greeting[1].toInt())
        report("socks-methods-received")
        check(methods.any { it.toInt() == 0 }) {
            "The controlled SOCKS upstream did not receive no-auth negotiation"
        }
        output.write(byteArrayOf(5, 0))
        report("socks-no-auth-response-sent")
    }

    private fun readConnectDestination(input: InputStream, output: OutputStream): ConnectDestination? {
        val header = try {
            readExact(input, 4)
        } catch (_: SocketTimeoutException) {
            report("client-idle-timeout")
            return null
        } catch (_: IOException) {
            report("client-idle-closed")
            return null
        }
        check(header[0].toInt() == 5 && header[2].toInt() == 0) {
            "The controlled SOCKS upstream received an invalid request header"
        }
        if (header[1].toInt() != 1) {
            report("socks-command-unsupported")
            output.write(byteArrayOf(5, 7, 0, 1, 127, 0, 0, 1, 0, 0))
            output.flush()
            report("socks-command-rejected")
            return null
        }
        report("socks-command-connect")
        val hostBytes = when (header[3].toInt()) {
            1 -> readExact(input, 4)
            3 -> error("The numeric SOCKS fixture does not accept domain destinations")
            4 -> readExact(input, 16)
            else -> error("sing-box used an unsupported SOCKS address type")
        }
        val portBytes = readExact(input, 2)
        report("socks-connect-received")
        val port = (portBytes[0].toInt() and 0xff) shl 8 or (portBytes[1].toInt() and 0xff)
        return ConnectDestination(hostBytes, port)
    }

    private class ConnectDestination(val hostBytes: ByteArray, val port: Int)

    private fun report(stage: String) {
        runCatching { reportProgress(stage) }
    }

    private fun reserveHttpRequest(hostBytes: ByteArray, port: Int) {
        val remaining = when {
            hostBytes.contentEquals(numericAddressBytes(destination)) -> httpRequestsRemaining
            ipv6Destination != null && hostBytes.contentEquals(numericAddressBytes(ipv6Destination)) ->
                ipv6RequestsRemaining
            else -> null
        }
        check(remaining != null && port == destinationPort) {
            "The installed VPN routed an unexpected HTTP destination through the controlled upstream"
        }
        check(remaining.getAndDecrement() > 0) { "The installed VPN issued an unexpected HTTP request" }
    }

    override fun close() {
        if (closedServer.compareAndSet(false, true)) server.close()
        activeClients.forEach { client -> runCatching(client::close) }
        if (Thread.currentThread() !== worker) worker.join(2_000)
    }

    private fun readExact(socket: java.io.InputStream, count: Int): ByteArray {
        val bytes = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val read = socket.read(bytes, offset, count - offset)
            if (read < 0) throw IOException("SOCKS connection closed during a protocol frame")
            offset += read
        }
        return bytes
    }

    private fun numericAddressBytes(address: String): ByteArray {
        val ipv4 = address.matches(Regex("(?:[0-9]{1,3}\\.){3}[0-9]{1,3}"))
        val ipv6 = ':' in address && address.matches(Regex("[0-9a-fA-F:.]+"))
        require(ipv4 || ipv6) { "The controlled SOCKS fixture requires a numeric destination address" }
        val bytes = InetAddress.getByName(address).address
        require(bytes.size == if (ipv4) 4 else 16) {
            "The controlled SOCKS fixture received an invalid numeric destination address"
        }
        return bytes
    }
}

internal class DirectProbeServer(private val marker: String, private val probes: Int) : AutoCloseable {
    private val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
    private val closed = AtomicBoolean(false)
    private val worker = Thread({
        try {
            repeat(probes) {
                server.accept().use { socket ->
                    socket.soTimeout = 5_000
                    socket.getInputStream().readNBytes("probe".length)
                    socket.getOutputStream().write(marker.toByteArray(StandardCharsets.US_ASCII))
                    socket.getOutputStream().flush()
                }
            }
        } catch (_: IOException) {
            if (!closed.get()) throw IllegalStateException("The ordinary-network probe failed")
        }
    }, "ozero-installed-vpn-direct-probe").apply {
        isDaemon = true
        start()
    }

    fun request(): String = Socket().use { socket ->
        socket.connect(InetSocketAddress("127.0.0.1", server.localPort), 3_000)
        socket.soTimeout = 3_000
        socket.getOutputStream().write("probe".toByteArray(StandardCharsets.US_ASCII))
        socket.getInputStream().readNBytes(marker.length).toString(StandardCharsets.US_ASCII)
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        server.close()
        worker.join(2_000)
    }
}

internal fun requestInstalledHttpMarker(
    destination: String,
    port: Int,
    onConnected: () -> Unit = {},
    reportStage: (String) -> Unit = {},
): String = Socket().use { socket ->
    socket.connect(InetSocketAddress(destination, port), 8_000)
    onConnected()
    socket.soTimeout = 8_000
    socket.getOutputStream().write(
        "GET /ozero-vpn-smoke HTTP/1.1\r\nHost: ozero.test\r\nConnection: close\r\n\r\n"
            .toByteArray(StandardCharsets.US_ASCII),
    )
    reportStage("http-request-sent")
    readInstalledHttpMarker(socket.getInputStream(), reportStage)
}

internal fun readInstalledHttpMarker(input: InputStream, reportStage: (String) -> Unit = {}): String {
    val first = input.read()
    if (first < 0) throw IOException("The smoke HTTP stream closed before its response")
    return try {
        parseInstalledHttpMarker(input, first, reportStage)
    } catch (failure: IOException) {
        throw ProtocolException("Incomplete smoke HTTP response").apply { initCause(failure) }
    }
}

private fun parseInstalledHttpMarker(input: InputStream, first: Int, reportStage: (String) -> Unit): String {
    val headers = readHttpHeaders(input, first).split("\r\n")
    reportStage("http-response-headers-received")
    check(headers.first() == "HTTP/1.1 200 OK") { "The smoke HTTP response did not return 200" }
    reportStage("http-response-status-verified")
    val length = headers.drop(1)
        .singleOrNull { it.startsWith("Content-Length:", ignoreCase = true) }
        ?.substringAfter(':')?.trim()?.toIntOrNull()
    check(length != null && length in 1..16_384) { "The smoke HTTP response has an invalid Content-Length" }
    val body = input.readNBytes(length)
    check(body.size == length) { "The smoke HTTP response ended before its marker" }
    val closesConnection = headers.drop(1).any {
        it.startsWith("Connection:", ignoreCase = true) &&
            it.substringAfter(':').split(',').any { token -> token.trim().equals("close", ignoreCase = true) }
    }
    // Explicitly closed responses must end at the frame boundary. Persistent responses need no EOF.
    val hasNoSurplus = if (closesConnection) input.read() == -1 else input.available() == 0
    check(hasNoSurplus) { "The smoke HTTP response exceeded its Content-Length" }
    reportStage("http-response-body-received")
    return body.toString(StandardCharsets.US_ASCII)
}

private fun readHttpHeaders(input: InputStream, first: Int = input.read()): String {
    val bytes = ByteArrayOutputStream()
    val tail = ByteArray(4)
    while (bytes.size() < 16_384) {
        val value = if (bytes.size() == 0) first else input.read()
        if (value < 0) throw IOException("The smoke HTTP stream closed before its headers ended")
        bytes.write(value)
        System.arraycopy(tail, 1, tail, 0, 3)
        tail[3] = value.toByte()
        if (tail.contentEquals(byteArrayOf(13, 10, 13, 10))) {
            return bytes.toByteArray().toString(StandardCharsets.US_ASCII)
        }
    }
    throw IOException("The smoke HTTP headers exceeded the limit")
}

internal object InstalledDnsProbe {
    const val PORT = 53

    val query = dnsFrame("4f5a01000001000000000000056f7a65726f04746573740000010001")
    val response = dnsFrame("4f5a81800001000100000000056f7a65726f04746573740000010001c00c000100010000003c0004cb007108")

    fun verify(destination: String, port: Int = PORT) {
        Socket().use { socket ->
            socket.connect(InetSocketAddress(destination, port), 8_000)
            socket.soTimeout = 8_000
            socket.getOutputStream().write(query)
            val actual = socket.getInputStream().readNBytes(response.size)
            check(actual.contentEquals(response)) {
                "DNS did not return the controlled answer through the installed tunnel"
            }
        }
    }

    @OptIn(ExperimentalStdlibApi::class)
    private fun dnsFrame(payload: String): ByteArray {
        val message = payload.hexToByteArray()
        return byteArrayOf((message.size ushr 8).toByte(), message.size.toByte()) + message
    }
}
