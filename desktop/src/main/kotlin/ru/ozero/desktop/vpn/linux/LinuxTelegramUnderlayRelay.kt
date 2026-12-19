package ru.ozero.desktop.vpn.linux

import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import javax.net.SocketFactory
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.UUID
import org.json.JSONObject
import ru.ozero.desktop.engines.tgwss.TelegramDestination
import ru.ozero.desktop.engines.tgwss.TelegramUnderlaySocketFactory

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

class LinuxTelegramUnderlayRelay internal constructor(
    private val ownerUid: () -> Long,
    private val startLease: (String, JSONObject, Long) -> LinuxHelperSessionLease,
) {
    constructor() : this({ currentLinuxUid() }, { leaseId, request, timeout ->
        LinuxHelperSessionBroker.start(leaseId, request, timeout)
    })

    fun cancelPendingStart(): Boolean = runCatching {
        LinuxHelperSessionBroker.cancelPendingStartsAsync(
            setOf("tgwss-underlay", "tgwss-warp-egress"), CANCEL_TIMEOUT_MILLIS,
        )
    }.getOrDefault(false)

    fun start(): Session = startSession("tgwss-underlay", SOCKET_MARK, null, null)

    fun startWarpEgress(parentLeaseId: String, interfaceName: String): Session =
        startSession("tgwss-warp-egress", WARP_EGRESS_SOCKET_MARK, parentLeaseId, interfaceName)

    private fun startSession(
        mode: String,
        socketMark: Int,
        parentLeaseId: String?,
        interfaceName: String?,
    ): Session {
        require(System.getProperty("os.name").startsWith("Linux", ignoreCase = true)) {
            "TGWSS underlay relay is available on Linux only"
        }
        val leaseId = UUID.randomUUID().toString()
        var lease: LinuxHelperSessionLease? = null
        try {
            val request = buildStartRequest(
                ownerUid = ownerUid(),
                mode = mode,
                socketMark = socketMark,
                parentLeaseId = parentLeaseId,
                interfaceName = interfaceName,
            )
            lease = startLease(leaseId, request, READY_TIMEOUT_SECONDS * 1_000)
            if (lease.ready.ready != READY_LINE) {
                throw IOException("Linux TGWSS helper returned an invalid readiness status")
            }
            val port = lease.ready.port ?: throw IOException("Linux TGWSS helper returned no listening port")
            val token = lease.ready.token ?: throw IOException("Linux TGWSS helper returned no session token")
            if (token.size != TOKEN_SIZE || lease.exitSignal.isDone) {
                token.fill(0)
                throw IOException("Linux TGWSS helper returned invalid readiness metadata")
            }
            return Session(lease, port, token).also { token.fill(0) }
        } catch (failure: Throwable) {
            lease?.let { activeLease ->
                runCatching { activeLease.stop(CANCEL_TIMEOUT_MILLIS) }.onFailure(failure::addSuppressed)
            }
            if (failure is InterruptedException) {
                Thread.currentThread().interrupt()
                throw IOException("Interrupted while starting the Linux TGWSS underlay relay", failure)
            }
            if (failure is IOException) throw failure
            throw IOException("Could not start the Linux TGWSS underlay relay", failure)
        }
    }

    class Session internal constructor(
        private val lease: LinuxHelperSessionLease,
        val port: Int,
        token: ByteArray,
    ) : AutoCloseable {
        @Volatile
        private var closeRequested = false
        private var stopped = false
        private val secret = token.copyOf()
        val leaseId: String = lease.leaseId

        init {
            require(port in 1..65535)
            require(secret.size == TOKEN_SIZE)
        }

        fun socketFactory(): SocketFactory = TelegramUnderlaySocketFactory(::connectTelegram)

        internal fun connectWarpTarget(target: InetSocketAddress, timeoutMillis: Int): Socket {
            val address = target.address
                ?: throw IOException("WARP Telegram target must be resolved")
            if (address !is java.net.Inet4Address ||
                target.port != TELEGRAM_WSS_PORT ||
                TelegramDestination.resolve(address.hostAddress.substringBefore('%'), target.port) == null
            ) {
                throw IOException("WARP socket connector only permits allowlisted Telegram IPv4 TCP/443")
            }
            return connectTelegram(target, timeoutMillis)
        }

        private fun connectTelegram(destination: InetSocketAddress, timeoutMillis: Int): Socket {
            val address = destination.address
                ?: throw IOException("TGWSS underlay requires an already resolved destination")
            require(TelegramDestination.resolve(address.hostAddress, destination.port) != null) {
                "TGWSS underlay destination is not an allowed Telegram endpoint"
            }
            check(!closeRequested) { "Linux TGWSS underlay relay is closed" }
            val socket = Socket()
            try {
                socket.connect(InetSocketAddress("127.0.0.1", port), underlayConnectTimeoutMillis(timeoutMillis))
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
                output.write(
                    byteArrayOf(5, 1, 0, addressType.toByte()) + destinationBytes +
                        ByteBuffer.allocate(2).order(ByteOrder.BIG_ENDIAN).putShort(destination.port.toShort()).array()
                )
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

        @Synchronized
        override fun close() {
            closeRequested = true
            if (stopped) return
            try {
                lease.stop(CANCEL_TIMEOUT_MILLIS)
                stopped = true
            } catch (failure: LinuxHelperBrokerException) {
                if (failure.cause is InterruptedException) Thread.currentThread().interrupt()
                throw IOException("Could not stop the Linux TGWSS underlay relay", failure)
            } finally {
                secret.fill(0)
            }
        }
    }

    companion object {
        private const val READY_LINE = "READY"
        private const val SOCKET_MARK = 438
        private const val WARP_EGRESS_SOCKET_MARK = 439
        private const val TOKEN_SIZE = 32
        private const val TELEGRAM_WSS_PORT = 443
        private const val CONNECT_TIMEOUT_MILLIS = 5_000
        private const val SOCKS_USERNAME = "ozero-tgwss"
        private const val READY_TIMEOUT_SECONDS = 15L
        private const val CANCEL_TIMEOUT_MILLIS = 120_000L
        private const val MAX_READY_LINE_LENGTH = 100

        internal fun underlayConnectTimeoutMillis(requested: Int): Int =
            if (requested == 0) CONNECT_TIMEOUT_MILLIS else requested.coerceIn(1, CONNECT_TIMEOUT_MILLIS)

        internal fun buildStartRequest(
            ownerUid: Long,
            mode: String,
            socketMark: Int,
            parentLeaseId: String?,
            interfaceName: String?,
        ): JSONObject {
            require(ownerUid > 0)
            val request = JSONObject()
                .put("version", 1)
                .put("mode", mode)
                .put("ownerUid", ownerUid)
                .put("socketMark", socketMark)
            when (mode) {
                "tgwss-underlay" -> {
                    require(socketMark == SOCKET_MARK && parentLeaseId == null && interfaceName == null)
                }
                "tgwss-warp-egress" -> {
                    require(socketMark == WARP_EGRESS_SOCKET_MARK)
                    require(parentLeaseId?.matches(UUID_PATTERN) == true)
                    require(interfaceName?.matches(INTERFACE_NAME_PATTERN) == true)
                    request.put("parentLeaseId", parentLeaseId)
                    request.put("interfaceName", interfaceName)
                }
                else -> throw IllegalArgumentException("Unsupported TGWSS route mode")
            }
            return request
        }

        private val UUID_PATTERN =
            Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[1-8][0-9a-fA-F]{3}-[89aAbB][0-9a-fA-F]{3}-[0-9a-fA-F]{12}")
        private val INTERFACE_NAME_PATTERN = Regex("[A-Za-z0-9_.-]{1,15}")

        internal fun parseReady(line: ByteArray): Pair<Int, ByteArray> {
            try {
                if (line.size > MAX_READY_LINE_LENGTH ||
                    line.size < 6 + 1 + 1 + 43 ||
                    line[0] != 'R'.code.toByte() ||
                    line[1] != 'E'.code.toByte() ||
                    line[2] != 'A'.code.toByte() ||
                    line[3] != 'D'.code.toByte() ||
                    line[4] != 'Y'.code.toByte() ||
                    line[5] != ' '.code.toByte()
                ) {
                    throw IOException("Linux TGWSS helper returned an invalid readiness response")
                }
                var separator = 6
                while (separator < line.size && line[separator] != ' '.code.toByte()) separator++
                if (separator !in 7..11 ||
                    separator + 1 + 43 != line.size ||
                    line[6] !in '1'.code.toByte()..'9'.code.toByte()
                ) {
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
                                value != '-'.code.toByte() &&
                                value != '_'.code.toByte()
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
