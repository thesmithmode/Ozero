package ru.ozero.desktop.engines.byedpi

import java.io.DataInputStream
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import ru.ozero.enginesingbox.RoutedProbeCancellation
import ru.ozero.desktop.vpn.core.DesktopInternetVerifier
import ru.ozero.desktop.vpn.routing.UpstreamBypassResolver

internal enum class DesktopByeDpiProbeFailure { DNS, TIMEOUT, TLS, CONNECTION, HTTP }
internal data class DesktopByeDpiSiteResult(
    val host: String,
    val elapsedMillis: Long,
    val status: Int? = null,
    val failure: DesktopByeDpiProbeFailure? = null,
) {
    val successful: Boolean get() = failure == null && status in 200..399
}

internal fun resolveByeDpiProbeAddress(host: String): Inet4Address? =
    UpstreamBypassResolver().resolve(listOf(host), ipv6Enabled = false)
        .asSequence().map { InetAddress.getByName(it.substringBefore('/')) }
        .filterIsInstance<Inet4Address>()
        .firstOrNull { DesktopInternetVerifier.isGlobalAddress(it.hostAddress) }

/** Probes the requested numeric target only through the current native SOCKS listener. */
internal class DesktopByeDpiSiteProbe(
    private val deadlines: ScheduledExecutorService,
    private val tlsFactory: SSLSocketFactory = SSLSocketFactory.getDefault() as SSLSocketFactory,
    private val createSocket: () -> Socket = ::Socket,
    private val clock: () -> Long = System::nanoTime,
) {
    fun check(
        host: String,
        address: Inet4Address?,
        port: Int,
        timeoutMillis: Int,
        cancellation: RoutedProbeCancellation,
    ): DesktopByeDpiSiteResult {
        require(ByeDpiDesktopArguments.isDomain(host))
        require(port in 1..65_535 && timeoutMillis > 0)
        if (address == null) return DesktopByeDpiSiteResult(host, 0, failure = DesktopByeDpiProbeFailure.DNS)
        val started = clock()
        return try {
            val status = cancellation.withSocket(createSocket()) { connected ->
                val deadline = deadlines.schedule({
                    runCatching { connected.close() }
                }, timeoutMillis.toLong(), TimeUnit.MILLISECONDS)
                try {
                    connected.soTimeout = timeoutMillis
                    connected.connect(InetSocketAddress(LOOPBACK, port), timeoutMillis)
                    connectNumericSocks(connected, address, HTTPS_PORT)
                    verifyHttpsResponse(connected, host, timeoutMillis)
                } finally {
                    deadline.cancel(false)
                }
            }
            DesktopByeDpiSiteResult(
                host, elapsed(started), status,
                if (status in 200..399) null else DesktopByeDpiProbeFailure.HTTP,
            )
        } catch (_: SocketTimeoutException) {
            failedResult(host, started, timeoutMillis, DesktopByeDpiProbeFailure.TIMEOUT)
        } catch (_: SSLException) {
            failedResult(host, started, timeoutMillis, DesktopByeDpiProbeFailure.TLS)
        } catch (_: InvalidProbeHttpException) {
            failedResult(host, started, timeoutMillis, DesktopByeDpiProbeFailure.HTTP)
        } catch (_: Exception) {
            failedResult(host, started, timeoutMillis, DesktopByeDpiProbeFailure.CONNECTION)
        }
    }

    private fun failedResult(
        host: String,
        started: Long,
        timeoutMillis: Int,
        reason: DesktopByeDpiProbeFailure,
    ): DesktopByeDpiSiteResult {
        val elapsed = elapsed(started)
        val failure = if (elapsed >= timeoutMillis) DesktopByeDpiProbeFailure.TIMEOUT else reason
        return DesktopByeDpiSiteResult(host, elapsed, failure = failure)
    }

    private fun elapsed(started: Long): Long = TimeUnit.NANOSECONDS.toMillis((clock() - started).coerceAtLeast(0))

    private fun verifyHttpsResponse(socket: Socket, host: String, timeoutMillis: Int): Int {
        val tls = tlsFactory.createSocket(socket, host, HTTPS_PORT, true) as SSLSocket
        return tls.use {
            it.soTimeout = timeoutMillis
            it.sslParameters = it.sslParameters.apply {
                endpointIdentificationAlgorithm = "HTTPS"
                serverNames = listOf(SNIHostName(host))
            }
            it.startHandshake()
            it.outputStream.write(
                (
                    "GET / HTTP/1.1\r\nHost: $host\r\nRange: bytes=0-8191\r\n" +
                        "Connection: close\r\nAccept: */*\r\n\r\n"
                    ).toByteArray(Charsets.US_ASCII)
            )
            it.outputStream.flush()
            readHttpsResponse(DataInputStream(it.inputStream))
        }
    }

    private companion object {
        val LOOPBACK: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        const val HTTPS_PORT = 443
    }
}

internal fun connectNumericSocks(socket: Socket, address: Inet4Address, port: Int) {
    val output = socket.getOutputStream()
    val input = DataInputStream(socket.getInputStream())
    output.write(byteArrayOf(5, 1, 0))
    output.flush()
    checkSocks(input.readUnsignedByte() == 5 && input.readUnsignedByte() == 0)
    // ATYP 1: the marked native listener deliberately has domain destinations disabled.
    output.write(byteArrayOf(5, 1, 0, 1) + address.address + byteArrayOf((port shr 8).toByte(), port.toByte()))
    output.flush()
    checkSocks(input.readUnsignedByte() == 5 && input.readUnsignedByte() == 0 && input.readUnsignedByte() == 0)
    val boundSize = when (input.readUnsignedByte()) {
        1 -> 4
        3 -> input.readUnsignedByte()
        4 -> 16
        else -> throw IOException("Invalid SOCKS reply address")
    }
    input.readFully(ByteArray(boundSize + 2))
}

private fun checkSocks(valid: Boolean) {
    if (!valid) throw IOException("The native SOCKS listener rejected the numeric request")
}

private class InvalidProbeHttpException : IOException("Invalid HTTPS probe response")

/** Verify the HTTP response and a bounded body sample, not merely socket/TLS readiness. */
internal fun readHttpsResponse(input: DataInputStream): Int {
    var remaining = 16_384
    // HTTP/1.1 may send informational responses (e.g. 103 Early Hints)
    // before the final response. Bound both their count and combined bytes.
    repeat(9) {
        val head = readProbeResponseHead(input, remaining)
        remaining = head.remaining
        if (head.status !in 100..199) {
            val successfulWithBody = head.status in 200..299 && head.status != 204 && head.status != 205
            if (successfulWithBody && head.contentLength != 0L) {
                readProbeBodySample(input, head.contentLength, head.chunked)
            }
            return head.status
        }
        // The probe never requests an Upgrade, and interim responses must not
        // advertise a body that could be mistaken for a second response.
        if (head.status == 101 || head.contentLength != null || head.chunked) invalidProbeHttp()
    }
    invalidProbeHttp()
}

private data class ProbeResponseHead(
    val status: Int,
    val contentLength: Long?,
    val chunked: Boolean,
    val remaining: Int,
)

private fun readProbeResponseHead(input: DataInputStream, budget: Int): ProbeResponseHead {
    val statusLine = readProbeLine(input)
    val match = HTTP_STATUS.matchEntire(statusLine) ?: invalidProbeHttp()
    val status = match.groupValues[1].toInt()
    var remaining = budget - statusLine.length - 2
    var contentLength: Long? = null
    var chunked = false
    while (remaining > 0) {
        val line = readProbeLine(input)
        remaining -= line.length + 2
        if (line.isEmpty()) {
            if (remaining < 0 || chunked && contentLength != null) invalidProbeHttp()
            return ProbeResponseHead(status, contentLength, chunked, remaining)
        }
        val header = line.substringBefore(':')
        if (':' !in line || !HTTP_HEADER_NAME.matches(header)) invalidProbeHttp()
        if (header.equals("Content-Length", ignoreCase = true)) {
            val length = line.substringAfter(':').trim().toLongOrNull() ?: invalidProbeHttp()
            if (length < 0 || (contentLength != null && contentLength != length)) invalidProbeHttp()
            contentLength = length
        } else if (header.equals("Transfer-Encoding", ignoreCase = true)) {
            if (chunked || !line.substringAfter(':').trim().equals("chunked", ignoreCase = true)) invalidProbeHttp()
            chunked = true
        }
    }
    invalidProbeHttp()
}

private fun readProbeBodySample(input: DataInputStream, length: Long?, chunked: Boolean) {
    val sampleLimit = 8192
    val declared = if (chunked) {
        readProbeLine(input).substringBefore(';').trim().toLongOrNull(16)?.takeIf { it >= 0 }
            ?: invalidProbeHttp()
    } else {
        length
    }
    if (declared != null) {
        // A zero first chunk claims the entire body is finished. It still
        // requires the trailer section's terminating CRLF (RFC 9112).
        if (chunked && declared == 0L) {
            readProbeTrailers(input)
            return
        }
        input.readFully(ByteArray(minOf(declared, sampleLimit.toLong()).toInt()))
        if (chunked && declared <= sampleLimit.toLong()) {
            if (input.read() != 13 || input.read() != 10) invalidProbeHttp()
        }
        return
    }
    val sample = ByteArray(sampleLimit)
    var received = 0
    while (received < sample.size) {
        val count = input.read(sample, received, sample.size - received)
        if (count < 0) break
        received += count
    }
    if (received == 0) invalidProbeHttp()
}

private fun readProbeTrailers(input: DataInputStream) {
    var remaining = 16_384
    while (remaining > 0) {
        val line = readProbeLine(input)
        remaining -= line.length + 2
        if (line.isEmpty() && remaining >= 0) return
        if (':' !in line || !HTTP_HEADER_NAME.matches(line.substringBefore(':'))) invalidProbeHttp()
    }
    invalidProbeHttp()
}

private fun invalidProbeHttp(): Nothing = throw InvalidProbeHttpException()

private fun readProbeLine(input: DataInputStream): String {
    val bytes = StringBuilder()
    while (bytes.length < 4096) {
        val current = input.read()
        if (current == -1) invalidProbeHttp()
        if (current == 13) {
            if (input.read() != 10) invalidProbeHttp()
            return bytes.toString()
        }
        if (current == 10 || current == 0) invalidProbeHttp()
        bytes.append(current.toChar())
    }
    invalidProbeHttp()
}

private val HTTP_STATUS = Regex("HTTP/1\\.[01] ([1-5][0-9]{2})(?: .*)?")

private val HTTP_HEADER_NAME = Regex("[A-Za-z0-9!#$%&'*+.^_`|~-]+")
