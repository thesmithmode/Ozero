package ru.ozero.desktop.vpn.linux

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.DatagramChannel
import java.net.StandardProtocolFamily
import java.util.Base64
import ru.ozero.desktop.engines.tgwss.WarpSocksSocketFactory
import ru.ozero.desktop.engines.warp.WarpScopedDatagramAssociation
import java.nio.charset.StandardCharsets
import java.util.UUID
import javax.net.SocketFactory
import org.json.JSONObject
import ru.ozero.desktop.engines.tgwss.TelegramDestination
import ru.ozero.desktop.engines.tgwss.TelegramUnderlaySocketFactory
import ru.ozero.desktop.engines.tgwss.isTelegramWssWarpDnsTarget
import ru.ozero.desktop.engines.tgwss.isTelegramWssWarpTarget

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

/** A failed relay startup whose exact broker lease still needs cleanup. */
internal class LinuxTelegramRelayStartupFailure(
    failure: IOException,
    val pendingCleanup: AutoCloseable,
) : IOException(failure.message, failure) {
    init {
        failure.suppressed.forEach(::addSuppressed)
    }
}

class LinuxTelegramUnderlayRelay internal constructor(
    private val ownerUid: () -> Long,
    private val stopLease: (String, Long) -> Unit,
    private val startLease: (String, JSONObject, Long, (String) -> Unit) -> LinuxHelperSessionLease,
) {
    constructor() : this({ currentLinuxUid() }, LinuxHelperSessionBroker::stop, LinuxHelperSessionBroker::start)

    fun cancelPendingStart(): Boolean = runCatching {
        LinuxHelperSessionBroker.cancelPendingStartsAsync(
            setOf("tgwss-underlay", "tgwss-warp-egress"), CANCEL_TIMEOUT_MILLIS,
        )
    }.getOrDefault(false)

    fun start(): Session = startSession("tgwss-underlay", SOCKET_MARK, null, null)

    fun startWarpEgress(parentLeaseId: String, interfaceName: String): Session =
        startSession("tgwss-warp-egress", WARP_EGRESS_SOCKET_MARK, parentLeaseId, interfaceName)

    internal fun startWarpFullEgress(parentLeaseId: String, interfaceName: String, ipv6Enabled: Boolean): Session =
        startSession("tgwss-warp-egress", WARP_EGRESS_SOCKET_MARK, parentLeaseId, interfaceName, ipv6Enabled)

    private fun startSession(
        mode: String,
        socketMark: Int,
        parentLeaseId: String?,
        interfaceName: String?,
        fullFallbackIpv6: Boolean? = null,
    ): Session {
        require(System.getProperty("os.name").startsWith("Linux", ignoreCase = true)) {
            "TGWSS underlay relay is available on Linux only"
        }
        val leaseId = UUID.randomUUID().toString()
        var lease: LinuxHelperSessionLease? = null
        var cleanupPending = false
        try {
            val request = buildStartRequest(
                ownerUid = ownerUid(),
                mode = mode,
                socketMark = socketMark,
                parentLeaseId = parentLeaseId,
                interfaceName = interfaceName,
                fullFallbackIpv6 = fullFallbackIpv6,
            )
            lease = startLease(leaseId, request, READY_TIMEOUT_SECONDS * 1_000) { pendingId ->
                check(pendingId == leaseId) { "Unexpected TGWSS cleanup lease identity" }
                cleanupPending = true
            }
            val (port, token) = validatedRelayReadiness(lease)
            return Session(lease, port, token, fullFallbackIpv6).also { token.fill(0) }
        } catch (failure: Throwable) {
            lease?.let { activeLease ->
                activeLease.ready.token?.fill(0)
                runCatching { activeLease.stop(CANCEL_TIMEOUT_MILLIS) }.onFailure { stopFailure ->
                    if (stopFailure !== failure) failure.addSuppressed(stopFailure)
                    cleanupPending = true
                }
            }
            val reported = when (failure) {
                is InterruptedException -> {
                    Thread.currentThread().interrupt()
                    IOException("Interrupted while starting the Linux TGWSS underlay relay", failure)
                }
                is IOException -> failure
                else -> IOException("Could not start the Linux TGWSS underlay relay", failure)
            }
            if (cleanupPending) {
                throw LinuxTelegramRelayStartupFailure(
                    reported,
                    AutoCloseable {
                        retryStartupCleanup(leaseId)
                    },
                )
            }
            throw reported
        }
    }

    private fun retryStartupCleanup(leaseId: String) {
        try {
            stopLease(leaseId, CANCEL_TIMEOUT_MILLIS)
        } catch (failure: LinuxHelperBrokerException) {
            if (failure.cause is InterruptedException) Thread.currentThread().interrupt()
            throw IOException("Could not stop the pending Linux TGWSS relay", failure)
        }
    }

    private fun validatedRelayReadiness(lease: LinuxHelperSessionLease): Pair<Int, ByteArray> {
        if (lease.ready.ready != READY_LINE) {
            throw IOException("Linux TGWSS helper returned an invalid readiness status")
        }
        val port = lease.ready.port
        val token = lease.ready.token
        val validEndpoint = lease.ready.pid == null && port != null && port in 1..65535
        if (!validEndpoint || token?.size != TOKEN_SIZE || lease.exitSignal.isDone) {
            throw IOException(
                when {
                    port == null -> "Linux TGWSS helper returned no listening port"
                    token == null -> "Linux TGWSS helper returned no session token"
                    else -> "Linux TGWSS helper returned invalid readiness metadata"
                }
            )
        }
        return checkNotNull(port) to checkNotNull(token)
    }

    class Session internal constructor(
        private val lease: LinuxHelperSessionLease,
        val port: Int,
        token: ByteArray,
        private val fullFallbackIpv6: Boolean? = null,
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

        fun socketFactory(): SocketFactory = TelegramUnderlaySocketFactory { target, timeout ->
            connectTelegram(target, timeout)
        }

        internal fun connectWarpTarget(target: InetSocketAddress, timeoutMillis: Int): Socket {
            if (!isTelegramWssWarpTarget(target)) {
                throw IOException("WARP socket connector only permits allowlisted IPv4 TCP/443")
            }
            return connectTelegram(target, timeoutMillis, warpEgress = true)
        }

        private fun connectTelegram(
            destination: InetSocketAddress,
            timeoutMillis: Int,
            warpEgress: Boolean = false,
        ): Socket {
            val address = destination.address
                ?: throw IOException("TGWSS underlay requires an already resolved destination")
            require(
                TelegramDestination.resolve(address.hostAddress, destination.port) != null ||
                    (warpEgress && isTelegramWssWarpDnsTarget(destination)),
            ) {
                "TGWSS underlay destination is not an allowed Telegram endpoint"
            }
            return connectRelayTarget(destination, timeoutMillis)
        }

        internal fun connectFullWarpTarget(destination: InetSocketAddress, timeoutMillis: Int): Socket {
            val address = destination.address ?: throw IOException("WARP requires a resolved public destination")
            check(fullFallbackIpv6 != null && (address.address.size == 4 || fullFallbackIpv6)) {
                "This WARP relay does not permit the requested address family"
            }
            return connectRelayTarget(destination, timeoutMillis)
        }

        internal fun fullWarpDnsSocketFactory(): SocketFactory {
            check(fullFallbackIpv6 != null && !closeRequested)
            return WarpSocksSocketFactory(
                port, SOCKS_USERNAME, Base64.getUrlEncoder().withoutPadding().encodeToString(secret),
            )
        }

        internal fun openFullWarpUdpAssociation(): WarpScopedDatagramAssociation {
            check(fullFallbackIpv6 != null && !closeRequested)
            val channel = DatagramChannel.open(StandardProtocolFamily.INET)
            val control = Socket()
            try {
                channel.bind(InetSocketAddress("127.0.0.1", 0))
                control.connect(InetSocketAddress("127.0.0.1", port), CONNECT_TIMEOUT_MILLIS)
                control.soTimeout = CONNECT_TIMEOUT_MILLIS
                val input = control.getInputStream()
                val output = control.getOutputStream()
                authenticateSocks(input, output)
                val localPort = (channel.localAddress as InetSocketAddress).port
                output.write(
                    byteArrayOf(5, 3, 0, 1, 127, 0, 0, 1) +
                        ByteBuffer.allocate(2).order(ByteOrder.BIG_ENDIAN).putShort(localPort.toShort()).array()
                )
                output.flush()
                val response = input.readExact(10)
                if (!response.copyOfRange(0, 8).contentEquals(byteArrayOf(5, 0, 0, 1, 127, 0, 0, 1))) {
                    throw IOException("The WARP UDP relay did not return a private IPv4 loopback endpoint")
                }
                val relayPort = ((response[8].toInt() and 0xff) shl 8) or (response[9].toInt() and 0xff)
                check(relayPort in 1..65535 && !closeRequested)
                channel.connect(InetSocketAddress("127.0.0.1", relayPort))
                channel.configureBlocking(false)
                control.soTimeout = 0
                return WarpScopedDatagramAssociation(control, channel)
            } catch (failure: Throwable) {
                runCatching(channel::close).onFailure(failure::addSuppressed)
                runCatching(control::close).onFailure(failure::addSuppressed)
                throw failure
            }
        }

        private fun connectRelayTarget(destination: InetSocketAddress, timeoutMillis: Int): Socket {
            val address = checkNotNull(destination.address)
            check(!closeRequested) { "Linux TGWSS underlay relay is closed" }
            val socket = Socket()
            try {
                socket.connect(InetSocketAddress("127.0.0.1", port), underlayConnectTimeoutMillis(timeoutMillis))
                socket.soTimeout = CONNECT_TIMEOUT_MILLIS
                val input = socket.getInputStream()
                val output = socket.getOutputStream()
                authenticateSocks(input, output)
                connectSocksTarget(input, output, address, destination.port)
                socket.soTimeout = 0
                return socket
            } catch (failure: Throwable) {
                runCatching { socket.close() }
                if (failure is IOException) throw failure
                throw IOException("Could not establish a Linux TGWSS underlay connection", failure)
            }
        }

        private fun authenticateSocks(input: InputStream, output: OutputStream) {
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
        }

        private fun connectSocksTarget(input: InputStream, output: OutputStream, address: InetAddress, port: Int) {
            val destinationBytes = address.address
            val addressType = if (destinationBytes.size == 4) 1 else 4
            output.write(
                byteArrayOf(5, 1, 0, addressType.toByte()) + destinationBytes +
                    ByteBuffer.allocate(2).order(ByteOrder.BIG_ENDIAN).putShort(port.toShort()).array(),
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
        private val READY_PREFIX = "$READY_LINE ".toByteArray(Charsets.US_ASCII)
        private const val SOCKET_MARK = 438
        private const val WARP_EGRESS_SOCKET_MARK = 439
        private const val TOKEN_SIZE = LinuxHelperRelayToken.SIZE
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
            fullFallbackIpv6: Boolean? = null,
        ): JSONObject {
            require(ownerUid in 1..MAX_LINUX_UID)
            val request = JSONObject()
                .put("version", 1)
                .put("mode", mode)
                .put("ownerUid", ownerUid)
                .put("socketMark", socketMark)
            when (mode) {
                "tgwss-underlay" -> {
                    require(socketMark == SOCKET_MARK && parentLeaseId == null && interfaceName == null)
                    require(fullFallbackIpv6 == null)
                }
                "tgwss-warp-egress" -> {
                    require(socketMark == WARP_EGRESS_SOCKET_MARK)
                    require(parentLeaseId?.matches(UUID_PATTERN) == true)
                    validateLinuxHelperInterfaceName(requireNotNull(interfaceName))
                    request.put("parentLeaseId", parentLeaseId)
                    request.put("interfaceName", interfaceName)
                    fullFallbackIpv6?.let { request.put("fullFallback", true).put("ipv6Enabled", it) }
                }
                else -> throw IllegalArgumentException("Unsupported TGWSS route mode")
            }
            return request
        }

        private val UUID_PATTERN =
            Regex("[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")

        internal fun parseReady(line: ByteArray): Pair<Int, ByteArray> {
            try {
                val minimum = READY_PREFIX.size + 2 + LinuxHelperRelayToken.ENCODED_SIZE
                if (line.size !in minimum..MAX_READY_LINE_LENGTH ||
                    READY_PREFIX.indices.any { line[it] != READY_PREFIX[it] }
                ) {
                    throw IOException("Linux TGWSS helper returned an invalid readiness response")
                }
                var separator = READY_PREFIX.size
                while (separator < line.size && line[separator] != ' '.code.toByte()) separator++
                if (separator - READY_PREFIX.size !in 1..5 ||
                    separator + 1 + LinuxHelperRelayToken.ENCODED_SIZE != line.size ||
                    line[READY_PREFIX.size] !in '1'.code.toByte()..'9'.code.toByte()
                ) {
                    throw IOException("Linux TGWSS helper returned invalid readiness metadata")
                }
                var port = 0
                for (index in READY_PREFIX.size until separator) {
                    val digit = line[index] - '0'.code.toByte()
                    if (digit !in 0..9) throw IOException("Linux TGWSS helper returned an invalid port")
                    port = port * 10 + digit
                }
                if (port !in 1..65535) throw IOException("Linux TGWSS helper returned an invalid port")

                val token = LinuxHelperRelayToken.decodeAndClear(line.copyOfRange(separator + 1, line.size))
                    ?: throw IOException("Linux TGWSS helper returned an invalid authentication token")
                return port to token
            } finally {
                line.fill(0)
            }
        }
    }
}
