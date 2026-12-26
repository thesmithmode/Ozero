package ru.ozero.desktop.vpn.core

import java.util.concurrent.CompletionStage

/** OS-independent parameters used when creating a packet tunnel device. */
data class TunnelOptions(
    val name: String = "ozero",
    val mtu: Int = DEFAULT_MTU,
    /** Interface addresses in CIDR notation, for example `10.0.0.1/24`. */
    val addresses: List<String> = emptyList(),
    /** Routes in CIDR notation; an empty list leaves route policy to the caller. */
    val routes: List<String> = emptyList(),
    /** DNS server IP addresses to apply with the tunnel, when supported by the OS provider. */
    val dnsServers: List<String> = emptyList(),
) {
    init {
        require(name.isNotBlank()) { "Tunnel name must not be blank" }
        require(mtu in MIN_MTU..MAX_MTU) { "MTU must be between $MIN_MTU and $MAX_MTU" }
    }

    companion object {
        const val DEFAULT_MTU = 1500
        const val MIN_MTU = 576
        const val MAX_MTU = 9000
    }
}

/**
 * An open OS packet interface. [readPacket] is non-blocking and returns null when no packet
 * is ready. [writePacket] sends one complete IP packet into the OS tunnel device.
 */
interface PacketTunnelDevice : AutoCloseable {
    val name: String
    fun readPacket(): ByteArray?
    fun writePacket(packet: ByteArray)
    override fun close()
}

/** Creates a platform-specific packet tunnel device and applies [TunnelOptions]. */
interface PacketTunnelProvider {
    fun open(options: TunnelOptions): PacketTunnelDevice
}

/** A local SOCKS proxy exposed by a running engine process. */
class ProxyEngineSession(
    val host: String,
    val port: Int,
    val onExit: CompletionStage<Int>? = null,
    val socksCredentials: SocksCredentials? = null,
    /** A local revision of the upstream connection, when the engine exposes one. */
    val readRevision: (() -> String?)? = null,
    /** Exact root-helper identity of an owned marked ByeDPI process, if present. */
    val linuxByeDpiLeaseId: String? = null,
    /** Exact selected numeric address emitted by the pinned native Opera runtime. */
    val operaSelectedUpstreamHost: String? = null,
    /** A local rejection observed by this particular sing-box child, without retaining its output. */
    internal val realityVerificationFailed: (() -> Boolean)? = null,
    private val closeAction: () -> Unit,
) : AutoCloseable {
    private val closeLock = Any()
    private var closed = false

    init {
        require(host.isNotBlank()) { "Proxy host must not be blank" }
        require(port in 1..65_535) { "Proxy port must be between 1 and 65535" }
    }

    /** Idempotently stop the engine process and release its resources. */
    override fun close() = synchronized(closeLock) {
        if (closed) return@synchronized
        closeAction()
        closed = true
    }

    fun isAlive(): Boolean = onExit?.toCompletableFuture()?.isDone != true
}

class SocksCredentials(val username: String, val password: String) {
    init {
        require(isValidValue(username)) { "Invalid SOCKS username" }
        require(isValidValue(password)) { "Invalid SOCKS password" }
    }

    override fun equals(other: Any?): Boolean =
        other is SocksCredentials && username == other.username && password == other.password

    override fun hashCode(): Int = 31 * username.hashCode() + password.hashCode()

    override fun toString(): String = "SocksCredentials(<redacted>)"

    private fun isValidValue(value: String): Boolean =
        value.isNotEmpty() &&
            value.toByteArray(Charsets.UTF_8).size <= MAX_CREDENTIAL_BYTES &&
            value.codePoints().noneMatch {
                Character.isISOControl(it) || it == 0x2028 || it == 0x2029 || it in 0xD800..0xDFFF
            }

    private companion object {
        const val MAX_CREDENTIAL_BYTES = 255
    }
}

/** Starts and stops an engine that exposes a local SOCKS proxy. */
interface DesktopProxyEngine {
    val id: String

    /** Start the engine from its serialized config and return its ready local proxy endpoint. */
    fun start(configJson: String): ProxyEngineSession
}

/** Implementations must bind their SOCKS listener to 127.0.0.1 before publishing a session. */
interface DesktopLoopbackOnlyProxyEngine : DesktopProxyEngine
