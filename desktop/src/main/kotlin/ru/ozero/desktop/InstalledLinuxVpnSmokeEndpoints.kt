package ru.ozero.desktop

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import ru.ozero.desktop.vpn.core.DesktopProxyEngine
import ru.ozero.desktop.vpn.core.ProxyEngineSession

internal class ControlledSocksProfileEngine(
    private val profileJson: String,
    private val destination: String,
    private val destinationPort: Int,
    private val marker: String,
) : DesktopProxyEngine, AutoCloseable {
    override val id = "ozero-installed-vpn-smoke"
    private val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
    private val closedServer = AtomicBoolean(false)
    val closed = AtomicBoolean(false)
    val observedDestination = AtomicReference<String?>(null)
    private val request = CompletableFuture<Unit>()
    private val worker = Thread(::serveOneRequest, "ozero-installed-vpn-smoke-endpoint").apply {
        isDaemon = true
        start()
    }

    override fun start(configJson: String): ProxyEngineSession {
        check(configJson == profileJson) { "The controlled VPN test profile changed unexpectedly" }
        return ProxyEngineSession("127.0.0.1", server.localPort) { close() }
    }

    fun awaitMarkerRequest() {
        request.get(10, TimeUnit.SECONDS)
    }

    private fun serveOneRequest() {
        try {
            server.soTimeout = 90_000
            server.accept().use { client ->
                client.soTimeout = 10_000
                val input = client.getInputStream()
                val output = client.getOutputStream()
                val hello = readExact(input, 2)
                check(hello[0].toInt() == 5 && hello[1].toInt() in 1..8) {
                    "HEV did not use the test profile SOCKS endpoint"
                }
                val methods = readExact(input, hello[1].toInt())
                check(methods.any { it.toInt() == 0 }) {
                    "The controlled profile endpoint did not receive SOCKS no-auth negotiation"
                }
                output.write(byteArrayOf(5, 0))
                val header = readExact(input, 4)
                check(header[0].toInt() == 5 && header[1].toInt() == 1 && header[2].toInt() == 0) {
                    "HEV did not issue a SOCKS CONNECT request"
                }
                val host = when (header[3].toInt()) {
                    1 -> InetAddress.getByAddress(readExact(input, 4)).hostAddress
                    3 -> String(readExact(input, readExact(input, 1)[0].toInt()), StandardCharsets.US_ASCII)
                    4 -> InetAddress.getByAddress(readExact(input, 16)).hostAddress
                    else -> error("HEV used an unsupported SOCKS address type")
                }
                val portBytes = readExact(input, 2)
                val port = (portBytes[0].toInt() and 0xff) shl 8 or (portBytes[1].toInt() and 0xff)
                observedDestination.set("$host:$port")
                check(host == destination && port == destinationPort) {
                    "The installed VPN routed an unexpected destination through the test endpoint"
                }
                output.write(byteArrayOf(5, 0, 0, 1, 127, 0, 0, 1, 0, 0))
                val httpRequest = readHttpHeaders(input)
                check(
                    httpRequest.startsWith("GET /ozero-vpn-smoke HTTP/1.1\r\n") &&
                        "\r\nHost: ozero.test\r\n" in httpRequest,
                ) {
                    "The expected marker request did not reach the controlled SOCKS endpoint"
                }
                val body = marker.toByteArray(StandardCharsets.US_ASCII)
                output.write(
                    ("HTTP/1.1 200 OK\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n")
                        .toByteArray(StandardCharsets.US_ASCII),
                )
                output.write(body)
                output.flush()
                request.complete(Unit)
            }
        } catch (failure: Throwable) {
            request.completeExceptionally(failure)
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        if (closedServer.compareAndSet(false, true)) server.close()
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

    private fun readHttpHeaders(input: java.io.InputStream): String {
        val bytes = ByteArrayOutputStream()
        val tail = ByteArray(4)
        while (bytes.size() < 16_384) {
            val value = input.read()
            if (value < 0) throw IOException("SOCKS connection closed before the marker request")
            bytes.write(value)
            System.arraycopy(tail, 1, tail, 0, 3)
            tail[3] = value.toByte()
            if (tail.contentEquals(byteArrayOf(13, 10, 13, 10))) {
                return bytes.toByteArray().toString(StandardCharsets.US_ASCII)
            }
        }
        throw IOException("The test HTTP request exceeded the header limit")
    }
}

internal class DirectProbeServer(private val marker: String) : AutoCloseable {
    private val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
    private val closed = AtomicBoolean(false)
    private val worker = Thread({
        try {
            repeat(2) {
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
