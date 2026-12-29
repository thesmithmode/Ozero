package ru.ozero.singboxconfig

import java.io.DataInputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.Proxy
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import org.json.JSONObject
import ru.ozero.singboxfmt.LocalProxyBean

/** Uses an existing Tor SOCKS listener. It never starts or stops the user's Tor process. */
class TorSession internal constructor(
    private val listener: (Int) -> Boolean = ::checkTorListener,
    private val check: (Int) -> Boolean,
) : LocalProxySession {
    constructor() : this(check = ::checkTorExit)

    private val lifecycleLock = Any()

    @Volatile private var active = false

    private val generation = AtomicLong()

    @Volatile override var port: Int = 0
        private set

    override suspend fun start(bean: LocalProxyBean): Int = synchronized(lifecycleLock) {
        require(bean.protocol == "tor" && bean.isValid()) { "Invalid Tor profile" }
        kotlin.check(!active) { "Tor session already active" }
        port = bean.serverPort
        generation.incrementAndGet()
        active = true
        port
    }

    override fun isReady(): Boolean {
        val current = generation.get()
        return active && runCatching { listener(port) }.getOrDefault(false) && active && generation.get() == current
    }

    override suspend fun verifyRoute(socksPort: Int): Boolean {
        val current = generation.get()
        return active &&
            socksPort in 1..65535 &&
            runCatching { check(socksPort) }.getOrDefault(false) &&
            active &&
            generation.get() == current
    }

    override suspend fun stop() {
        synchronized(lifecycleLock) {
            active = false
            generation.incrementAndGet()
        }
    }
}

private fun checkTorListener(port: Int): Boolean = Socket(Proxy.NO_PROXY).use { socket ->
    socket.connect(InetSocketAddress(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), port), 400)
    socket.soTimeout = 400
    socket.getOutputStream().apply {
        write(byteArrayOf(5, 1, 0))
        flush()
    }
    val input = socket.getInputStream()
    input.read() == 5 && input.read() == 0
}

private fun checkTorExit(port: Int): Boolean {
    val hostname = "check.torproject.org"
    val host = hostname.toByteArray(Charsets.US_ASCII)
    Socket().use { socket ->
        socket.connect(InetSocketAddress(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), port), 5000)
        socket.soTimeout = 10000
        val input = DataInputStream(socket.getInputStream())
        val out = socket.getOutputStream()
        out.write(byteArrayOf(5, 1, 0))
        out.flush()
        if (input.readUnsignedByte() != 5 || input.readUnsignedByte() != 0) return false
        out.write(byteArrayOf(5, 1, 0, 3, host.size.toByte()))
        out.write(host)
        out.write(byteArrayOf(1, 187.toByte()))
        out.flush()
        if (input.readUnsignedByte() != 5 ||
            input.readUnsignedByte() != 0 ||
            input.readUnsignedByte() != 0
        ) {
            return false
        }
        val length = when (input.readUnsignedByte()) {
            1 -> 4
            3 -> input.readUnsignedByte()
            4 -> 16
            else -> return false
        }
        input.readFully(ByteArray(length + 2))
        val tls = (SSLSocketFactory.getDefault() as SSLSocketFactory)
            .createSocket(socket, hostname, 443, true) as SSLSocket
        tls.use {
            it.soTimeout = 10000
            it.sslParameters = it.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
            it.startHandshake()
            it.outputStream.write(
                (
                    "GET /api/ip HTTP/1.1\r\nHost: $hostname\r\nConnection: close\r\n" +
                        "Accept: application/json\r\n\r\n"
                    ).toByteArray(Charsets.US_ASCII),
            )
            it.outputStream.flush()
            val response = it.inputStream.readNBytesLimited(32768).toString(Charsets.UTF_8)
            val boundary = response.indexOf("\r\n\r\n")
            if (boundary < 0 || !response.startsWith("HTTP/1.1 200 ")) return false
            val body = response.substring(boundary + 4)
            val start = body.indexOf('{')
            val end = body.lastIndexOf('}')
            return start >= 0 && end > start && JSONObject(body.substring(start, end + 1)).optBoolean("IsTor", false)
        }
    }
}

private fun java.io.InputStream.readNBytesLimited(limit: Int): ByteArray {
    val buffer = java.io.ByteArrayOutputStream()
    val bytes = ByteArray(2048)
    while (true) {
        val count = read(bytes)
        if (count < 0) break
        require(buffer.size() + count <= limit)
        buffer.write(bytes, 0, count)
    }
    return buffer.toByteArray()
}
