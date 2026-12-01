package ru.ozero.desktop.vpn.linux

import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketFactory
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import ru.ozero.desktop.engines.warp.WarpTargetSocketConnection
import ru.ozero.desktop.engines.warp.WarpTargetSocketConnector
import org.json.JSONObject

private fun InputStream.readExact(size: Int): ByteArray {
    val result = ByteArray(size)
    var offset = 0
    while (offset < size) {
        val count = read(result, offset, size - offset)
        if (count < 0) throw IOException("Linux TGWSS helper closed during SOCKS negotiation")
        offset += count
    }
    return result
}

class LinuxTelegramUnderlayRelay {
    fun start(): Session = startSession("start-tgwss-underlay", "tgwss-underlay", SOCKET_MARK, null, null)

    fun startWarpEgress(parentLeaseId: String, interfaceName: String): Session =
        startSession("start-tgwss-warp-egress", "tgwss-warp-egress", TGWSS_SOCKET_MARK, parentLeaseId, interfaceName)

    private fun startSession(
        operation: String,
        mode: String,
        socketMark: Int,
        parentLeaseId: String?,
        interfaceName: String?,
    ): Session {
        require(System.getProperty("os.name").startsWith("Linux", ignoreCase = true)) {
            "TGWSS underlay relay is available on Linux only"
        }
        require(isTrustedExecutable(Path.of(PKEXEC)) && isTrustedExecutable(Path.of(HELPER))) {
            "The installed Linux network helper is unavailable or unsafe"
        }
        val leaseId = UUID.randomUUID().toString()
        val process = ProcessBuilder(PKEXEC, HELPER, operation, leaseId)
            .redirectErrorStream(true)
            .start()
        val control = process.outputStream
        val ready = CompletableFuture<ByteArray>()
        val reader = Thread({ readReadyAndDrain(process.inputStream, ready) }, "ozero-tgwss-helper-$leaseId")
            .apply { isDaemon = true; start() }
        try {
            val ownerUid = Files.getAttribute(Path.of(System.getProperty("user.home")), "unix:uid") as Number
            val request = JSONObject()
                .put("version", 1)
                .put("mode", mode)
                .put("ownerUid", ownerUid.toInt())
                .put("socketMark", socketMark)
            if (parentLeaseId != null) request.put("parentLeaseId", parentLeaseId)
            if (interfaceName != null) request.put("interfaceName", interfaceName)
            control.write(request.toString().toByteArray(StandardCharsets.UTF_8))
            control.write('\n'.code)
            control.flush()
            val fields = parseReady(ready.get(READY_TIMEOUT_SECONDS, TimeUnit.SECONDS))
            try {
                check(process.isAlive) { "Linux TGWSS underlay helper exited after readiness" }
                return Session(leaseId, process, control, fields.first, fields.second, mode == "tgwss-warp-egress")
            } finally {
                fields.second.fill(0)
            }
        } catch (failure: Throwable) {
            ready.cancel(true)
            runCatching { control.close() }
            process.destroy()
            if (!process.waitFor(STOP_TIMEOUT_SECONDS, TimeUnit.SECONDS)) process.destroyForcibly()
            reader.interrupt()
            if (failure is InterruptedException) {
                Thread.currentThread().interrupt()
                throw IOException("Interrupted while starting the Linux TGWSS underlay relay", failure)
            }
            if (failure is TimeoutException) throw IOException("Linux TGWSS underlay relay did not become ready")
            if (failure is IOException) throw failure
            throw IOException("Could not start the Linux TGWSS underlay relay", failure)
        }
    }

    class Session internal constructor(
        val leaseId: String,
        private val helper: Process,
        private val control: java.io.OutputStream,
        val port: Int,
        token: ByteArray,
        private val warpEgress: Boolean,
    ) : AutoCloseable {
        private val closed = AtomicBoolean(false)
        private val secret = token.copyOf()

        init {
            require(port in 1..65535)
            require(secret.size == TOKEN_SIZE)
        }

        fun socketFactory(): SocketFactory = TelegramUnderlaySocketFactory(::connectTelegram)

        internal fun warpTargetSocketConnector(): WarpTargetSocketConnector {
            check(warpEgress) { "A WARP egress route lease is required" }
            return WarpTargetSocketConnector { target, timeoutMillis ->
                val address = target.address
                if (address !is java.net.Inet4Address || target.port != WARP_TARGET_PORT ||
                    TelegramDestination.resolve(address.hostAddress, target.port) == null
                ) {
                    throw IOException("TGWSS WARP target is not an allowed Telegram IPv4 endpoint")
                }
                val socket = connectTelegram(target, timeoutMillis)
                WarpTargetSocketConnection(target, socket)
            }
        }

        private fun connectTelegram(destination: InetSocketAddress, timeoutMillis: Int): Socket {
            val address = destination.address
                ?: throw IOException("TGWSS underlay requires an already resolved destination")
            require(destination.port == TELEGRAM_WSS_PORT && TelegramDestination.resolve(address.hostAddress, destination.port) != null) {
                "TGWSS underlay destination is not an allowed Telegram endpoint"
            }
            check(!closed.get()) { "Linux TGWSS underlay relay is closed" }
            val socket = Socket()
            try {
                socket.connect(InetSocketAddress("127.0.0.1", port), timeoutMillis.coerceIn(1, CONNECT_TIMEOUT_MILLIS))
                socket.soTimeout = CONNECT_TIMEOUT_MILLIS
                val input = socket.getInputStream()
                val output = socket.getOutputStream()
                output.write(byteArrayOf(5, 1, 2))
                output.flush()
                if (!input.readExact(2).contentEquals(byteArrayOf(5, 2))) {
                    throw IOException("Linux TGWSS helper rejected SOCKS authentication")
                }
                val username = SOCKS_USERNAME.toByteArray(StandardCharsets.US_ASCII)
                output.write(byteArrayOf(1, username.size.toByte()))
                output.write(username)
                output.write(secret.size)
                output.write(secret)
                output.flush()
                if (!input.readExact(2).contentEquals(byteArrayOf(1, 0))) {
                    throw IOException("Linux TGWSS helper rejected its session credential")
                }
                val destinationBytes = address.address
                val addressType = if (destinationBytes.size == 4) 1 else 4
                output.write(byteArrayOf(5, 1, 0, addressType.toByte()) + destinationBytes +
                    ByteBuffer.allocate(2).order(ByteOrder.BIG_ENDIAN).putShort(destination.port.toShort()).array())
                output.flush()
                val header = input.readExact(4)
                if (header[0].toInt() != 5 || header[1].toInt() != 0) {
                    throw IOException("Linux TGWSS helper could not connect through the underlay")
                }
                val addressLength = when (header[3].toInt()) {
                    1 -> 4
                    4 -> 16
                    3 -> input.readExact(1)[0].toInt() and 0xff
                    else -> throw IOException("Linux TGWSS helper returned an invalid SOCKS address")
                }
                input.readExact(addressLength + 2)
                socket.soTimeout = 0
                return socket
            } catch (failure: Throwable) {
                runCatching { socket.close() }
                if (failure is IOException) throw failure
                throw IOException("Could not establish a Linux TGWSS underlay connection", failure)
            }
        }

        override fun close() {
            closed.set(true)
            runCatching { control.close() }
            try {
                if (!helper.waitFor(STOP_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                    helper.destroy()
                    if (!helper.waitFor(FORCED_STOP_TIMEOUT_SECONDS, TimeUnit.SECONDS)) helper.destroyForcibly()
                }
                if (helper.isAlive) throw IOException("Linux TGWSS helper did not stop")
                if (helper.exitValue() != 0) throw IOException("Linux TGWSS helper stopped with an error")
            } catch (failure: InterruptedException) {
                helper.destroyForcibly()
                Thread.currentThread().interrupt()
                throw IOException("Interrupted while stopping the Linux TGWSS underlay relay", failure)
            } finally {
                secret.fill(0)
            }
        }
    }

    private fun isTrustedExecutable(path: Path): Boolean {
        return try {
            if (Files.isSymbolicLink(path) || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || !Files.isExecutable(path)) {
                false
            } else {
                val uid = Files.getAttribute(path, "unix:uid", LinkOption.NOFOLLOW_LINKS) as? Number
                val permissions = Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS)
                uid?.toInt() == 0 && java.nio.file.attribute.PosixFilePermission.GROUP_WRITE !in permissions &&
                    java.nio.file.attribute.PosixFilePermission.OTHERS_WRITE !in permissions
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun readReadyAndDrain(input: InputStream, ready: CompletableFuture<ByteArray>) {
        try {
            val line = readBoundedReadyLine(input)
            if (!ready.complete(line)) line.fill(0)
            while (input.read() >= 0) Unit
        } catch (failure: Throwable) {
            ready.completeExceptionally(failure)
        }
    }

    private fun readBoundedReadyLine(input: InputStream): ByteArray {
        val buffer = ByteArray(MAX_READY_LINE_LENGTH)
        var length = 0
        try {
            while (true) {
                val value = input.read()
                if (value < 0) throw IOException("Linux TGWSS helper closed before readiness")
                if (value == '\n'.code) {
                    if (length > 0 && buffer[length - 1] == '\r'.code.toByte()) length--
                    return buffer.copyOf(length)
                }
                if (length == buffer.size) throw IOException("Linux TGWSS helper readiness is oversized")
                buffer[length++] = value.toByte()
            }
        } finally {
            buffer.fill(0)
        }
    }

    companion object {
        private const val PKEXEC = "/usr/bin/pkexec"
        private const val HELPER = "/usr/libexec/ozero/ozero-net-helper"
        private const val SOCKET_MARK = 438
        private const val TGWSS_SOCKET_MARK = 439
        private const val TELEGRAM_WSS_PORT = 443
        private const val WARP_TARGET_PORT = 443
        private const val TOKEN_SIZE = 32
        private const val CONNECT_TIMEOUT_MILLIS = 5_000
        private const val SOCKS_USERNAME = "ozero-tgwss"
        private const val READY_TIMEOUT_SECONDS = 15L
        private const val STOP_TIMEOUT_SECONDS = 3L
        private const val FORCED_STOP_TIMEOUT_SECONDS = 2L
        private const val MAX_READY_LINE_LENGTH = 100

        internal fun parseReady(line: ByteArray): Pair<Int, ByteArray> {
            try {
                if (line.size > MAX_READY_LINE_LENGTH || line.size < 6 + 1 + 1 + 43 ||
                    line[0] != 'R'.code.toByte() || line[1] != 'E'.code.toByte() ||
                    line[2] != 'A'.code.toByte() || line[3] != 'D'.code.toByte() ||
                    line[4] != 'Y'.code.toByte() || line[5] != ' '.code.toByte()
                ) {
                    throw IOException("Linux TGWSS helper returned an invalid readiness response")
                }
                var separator = 6
                while (separator < line.size && line[separator] != ' '.code.toByte()) separator++
                if (separator !in 7..11 || separator + 1 + 43 != line.size || line[6] !in '1'.code.toByte()..'9'.code.toByte()) {
                    throw IOException("Linux TGWSS helper returned invalid readiness metadata")
                }
                var port = 0
                for (index in 6 until separator) {
                    val digit = line[index] - '0'.code.toByte()
                    if (digit !in 0..9) throw IOException("Linux TGWSS helper returned an invalid port")
                    port = port * 10 + digit
                }
                if (port !in 1..65535) throw IOException("Linux TGWSS helper returned an invalid port")

                val encoded = line.copyOfRange(separator + 1, line.size)
                val token = try {
                    if (encoded.any { value ->
                            value !in 'A'.code.toByte()..'Z'.code.toByte() &&
                                value !in 'a'.code.toByte()..'z'.code.toByte() &&
                                value !in '0'.code.toByte()..'9'.code.toByte() &&
                                value != '-'.code.toByte() && value != '_'.code.toByte()
                        }
                    ) {
                        throw IOException("Linux TGWSS helper returned an invalid authentication token")
                    }
                    Base64.getUrlDecoder().decode(encoded)
                } catch (_: IllegalArgumentException) {
                    throw IOException("Linux TGWSS helper returned an invalid authentication token")
                } finally {
                    encoded.fill(0)
                }
                if (token.size != TOKEN_SIZE) {
                    token.fill(0)
                    throw IOException("Linux TGWSS helper readiness values are invalid")
                }
                return port to token
            } finally {
                line.fill(0)
            }
        }

    }
}
