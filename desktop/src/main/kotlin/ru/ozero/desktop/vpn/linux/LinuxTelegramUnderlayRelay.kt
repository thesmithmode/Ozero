package ru.ozero.desktop.vpn.linux

import java.io.BufferedReader
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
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
    fun start(): Session {
        require(System.getProperty("os.name").startsWith("Linux", ignoreCase = true)) {
            "TGWSS underlay relay is available on Linux only"
        }
        require(isTrustedExecutable(Path.of(PKEXEC)) && isTrustedExecutable(Path.of(HELPER))) {
            "The installed Linux network helper is unavailable or unsafe"
        }
        val leaseId = UUID.randomUUID().toString()
        val process = ProcessBuilder(PKEXEC, HELPER, "start-tgwss-underlay", leaseId)
            .redirectErrorStream(true)
            .start()
        val control = process.outputStream
        val ready = CompletableFuture<String>()
        val reader = Thread({ readReadyAndDrain(process.inputStream, ready) }, "ozero-tgwss-helper-$leaseId")
            .apply { isDaemon = true; start() }
        try {
            val ownerUid = Files.getAttribute(Path.of(System.getProperty("user.home")), "unix:uid") as Number
            val request = JSONObject()
                .put("version", 1)
                .put("mode", "tgwss-underlay")
                .put("ownerUid", ownerUid.toInt())
                .put("socketMark", SOCKET_MARK)
            control.write(request.toString().toByteArray(StandardCharsets.UTF_8))
            control.write('\n'.code)
            control.flush()
            val fields = parseReady(ready.get(READY_TIMEOUT_SECONDS, TimeUnit.SECONDS))
            try {
                check(process.isAlive) { "Linux TGWSS underlay helper exited after readiness" }
                return Session(leaseId, process, control, fields.first, fields.second)
            } finally {
                fields.second.fill(0)
            }
        } catch (failure: Throwable) {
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
    ) : AutoCloseable {
        private val closed = AtomicBoolean(false)
        private val secret = token.copyOf()

        init {
            require(port in 1..65535)
            require(secret.size == TOKEN_SIZE)
        }

        fun socketFactory(): SocketFactory = TelegramUnderlaySocketFactory(::connectTelegram)

        private fun connectTelegram(destination: InetSocketAddress, timeoutMillis: Int): Socket {
            val address = destination.address
                ?: throw IOException("TGWSS underlay requires an already resolved destination")
            require(TelegramDestination.resolve(address.hostAddress, destination.port) != null) {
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
                output.write(byteArrayOf(1, username.size.toByte()) + username + byteArrayOf(secret.size.toByte()) + secret)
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
            if (!closed.compareAndSet(false, true)) return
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

    private fun readReadyAndDrain(input: java.io.InputStream, ready: CompletableFuture<String>) {
        try {
            val reader = BufferedReader(InputStreamReader(input, StandardCharsets.US_ASCII))
            val line = reader.readLine() ?: throw IOException("Linux TGWSS helper closed before readiness")
            if (line.length > MAX_READY_LINE_LENGTH) throw IOException("Linux TGWSS helper readiness is oversized")
            ready.complete(line)
            while (reader.read() >= 0) Unit
        } catch (failure: Throwable) {
            ready.completeExceptionally(failure)
        }
    }

    companion object {
        private const val PKEXEC = "/usr/bin/pkexec"
        private const val HELPER = "/usr/libexec/ozero/ozero-net-helper"
        private const val SOCKET_MARK = 438
        private const val TOKEN_SIZE = 32
        private const val CONNECT_TIMEOUT_MILLIS = 5_000
        private const val SOCKS_USERNAME = "ozero-tgwss"
        private val ALLOWED_PORTS = setOf(80, 443, 5222)
        private const val READY_TIMEOUT_SECONDS = 15L
        private const val STOP_TIMEOUT_SECONDS = 3L
        private const val FORCED_STOP_TIMEOUT_SECONDS = 2L
        private const val MAX_READY_LINE_LENGTH = 100
        private val READY_PATTERN = Regex("READY ([1-9][0-9]{0,4}) ([A-Za-z0-9_-]{43})")

        internal fun parseReady(line: String): Pair<Int, ByteArray> {
            val match = READY_PATTERN.matchEntire(line)
                ?: throw IOException("Linux TGWSS helper returned an invalid readiness response")
            val port = match.groupValues[1].toIntOrNull()
                ?: throw IOException("Linux TGWSS helper returned an invalid port")
            val token = runCatching { Base64.getUrlDecoder().decode(match.groupValues[2]) }
                .getOrElse { throw IOException("Linux TGWSS helper returned an invalid authentication token", it) }
            if (port !in 1..65535 || token.size != TOKEN_SIZE) {
                token.fill(0)
                throw IOException("Linux TGWSS helper readiness values are invalid")
            }
            return port to token
        }

    }
}
