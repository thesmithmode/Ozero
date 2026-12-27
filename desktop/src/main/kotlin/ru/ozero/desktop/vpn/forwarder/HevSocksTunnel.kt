package ru.ozero.desktop.vpn.forwarder

import ru.ozero.desktop.vpn.core.ProxyEngineSession
import ru.ozero.desktop.vpn.core.SocksCredentials
import ru.ozero.desktop.vpn.routing.RoutePlan
import java.io.IOException
import java.net.Inet6Address
import java.net.InetAddress
import java.util.concurrent.CompletionStage

enum class HevSocksUdpMode(val yamlValue: String) {
    TCP("tcp"),
    UDP("udp"),
}

data class HevSocksTunnelConfig(
    val interfaceName: String = "ozero",
    val mtu: Int = 1500,
    val ipv4Address: String = "198.18.0.1",
    val ipv6Address: String? = "fc00::1",
    val udpMode: HevSocksUdpMode = HevSocksUdpMode.UDP,
    val wintunRingCapacityBytes: Long = 4_194_304,
    val startupGraceMillis: Long = 250,
) {
    init {
        require(interfaceName.matches(Regex("(?i)ozero[A-Za-z0-9_.-]{0,9}"))) {
            "Tunnel interface name must use the reserved Ozero prefix and contain at most 14 safe characters"
        }
        require(mtu in 576..9000) { "Tunnel MTU must be between 576 and 9000" }
        require(parseHevIpv4(ipv4Address) != null) {
            "HEV tunnel IPv4 address must be a numeric IPv4 address"
        }
        require(ipv6Address == null || parseHevIpv6(ipv6Address) != null) {
            "HEV tunnel IPv6 address must be a numeric IPv6 address"
        }
        require(
            wintunRingCapacityBytes in 131_072L..67_108_864L &&
                (wintunRingCapacityBytes and (wintunRingCapacityBytes - 1L)) == 0L
        ) { "Wintun ring capacity must be a power of two from 131072 to 67108864 bytes" }
        require(startupGraceMillis in 0L..5_000L) { "Startup grace must be between 0 and 5000 ms" }
    }
}

@ConsistentCopyVisibility
data class SocksEndpoint internal constructor(val host: String, val port: Int) {
    init {
        require(isHevLoopback(host)) {
            "SOCKS endpoint must be a local loopback address"
        }
        require(port in 1..65_535)
    }
}

@ConsistentCopyVisibility
data class HevPrivilegedStartRequest internal constructor(
    val runtime: HevRuntimeIdentity,
    val proxyEndpoint: SocksEndpoint,
    val tunnel: HevSocksTunnelConfig,
    val socketMark: Int?,
    val socksCredentials: SocksCredentials? = null,
) {
    init {
        require(
            runtime.version == when (runtime.platform) {
                HevRuntimePlatform.LINUX_X86_64 -> "2.20.0-ozero.1"
                HevRuntimePlatform.WINDOWS_X86_64 -> "2.20.0"
            }
        )
        require(runtime.executableSha256.matches(Regex("[a-f0-9]{64}")))
        require(runtime.wintunDllSha256 == null || runtime.wintunDllSha256.matches(Regex("[a-f0-9]{64}")))
        require(socketMark == (if (runtime.platform == HevRuntimePlatform.LINUX_X86_64) 438 else null))
        require((runtime.platform == HevRuntimePlatform.WINDOWS_X86_64) == (runtime.wintunDllSha256 != null))
    }
}

interface HevProcessHandle : AutoCloseable {
    val onExit: CompletionStage<Int>
    fun observeExit(action: () -> Unit) {
        onExit.whenComplete { _, _ -> action() }
    }
    fun isAlive(): Boolean
    fun awaitExit(timeoutMillis: Long): Boolean
    fun exitCodeOrNull(): Int?
    val ownsRoutePlan: Boolean get() = false
    override fun close()
}

fun interface HevPrivilegedProvider {
    fun start(request: HevPrivilegedStartRequest): HevProcessHandle
    fun start(request: HevPrivilegedStartRequest, routePlan: RoutePlan): HevProcessHandle = start(request)
}

class HevSocksTunnel private constructor(
    val config: HevSocksTunnelConfig,
    val proxyEndpoint: SocksEndpoint,
    val socketMark: Int?,
    private val process: HevProcessHandle,
    private val proxySession: ProxyEngineSession,
) : AutoCloseable {
    private val closeLock = Any()
    private var processClosed = false
    private var proxyReleased = false
    private val processExitSignal = process.onExit

    val interfaceName: String get() = config.interfaceName
    val ownsRoutePlan: Boolean get() = process.ownsRoutePlan
    val processExit: CompletionStage<Int> get() = processExitSignal
    val engineExit: CompletionStage<Int>? get() = proxySession.onExit

    init {
        process.observeExit { releaseProxySession() }
    }

    // The Linux handle dispatches pending helper events away from its
    // response-reader thread; do not bypass that ownership boundary.
    internal fun observeProcessExit(action: (Int?, Throwable?) -> Unit) {
        process.observeExit {
            processExitSignal.whenComplete { code, failure -> action(code, failure) }
        }
    }

    fun isProcessAlive(): Boolean = process.isAlive()

    fun isEngineAlive(): Boolean = proxySession.isAlive()

    fun exitCodeOrNull(): Int? = process.exitCodeOrNull()

    override fun close() {
        synchronized(closeLock) {
            var failure: Throwable? = null
            if (!processClosed) {
                try {
                    process.close()
                    processClosed = true
                } catch (stopFailure: Throwable) {
                    failure = stopFailure
                }
            }
            try {
                releaseProxySessionLocked()
            } catch (releaseFailure: Throwable) {
                val previous = failure
                if (previous == null) failure = releaseFailure else previous.addSuppressed(releaseFailure)
            }
            failure?.let { throw it }
        }
    }

    private fun releaseProxySession() = synchronized(closeLock) {
        releaseProxySessionLocked()
    }

    private fun releaseProxySessionLocked() {
        if (proxyReleased) return
        proxySession.close()
        proxyReleased = true
    }

    companion object {
        private const val LINUX_SOCKET_MARK = 438

        fun start(
            proxySession: ProxyEngineSession,
            provider: HevPrivilegedProvider,
            config: HevSocksTunnelConfig = HevSocksTunnelConfig(),
            routePlan: RoutePlan? = null,
        ): HevSocksTunnel = startWithRuntime(
            proxySession,
            provider,
            config,
            routePlan,
            HevRuntimeResolver::current,
        )

        internal fun startWithRuntime(
            proxySession: ProxyEngineSession,
            provider: HevPrivilegedProvider,
            config: HevSocksTunnelConfig,
            routePlan: RoutePlan?,
            runtimeIdentityProvider: () -> HevRuntimeIdentity,
        ): HevSocksTunnel {
            var process: HevProcessHandle? = null
            try {
                val endpoint = normalizeLoopbackEndpoint(proxySession)
                val runtime = runtimeIdentityProvider()
                val socketMark = if (runtime.platform == HevRuntimePlatform.LINUX_X86_64) LINUX_SOCKET_MARK else null
                val request = HevPrivilegedStartRequest(
                    runtime = runtime,
                    proxyEndpoint = endpoint,
                    tunnel = config,
                    socketMark = socketMark,
                    socksCredentials = proxySession.socksCredentials,
                )
                val started = routePlan?.let { provider.start(request, it) } ?: provider.start(request)
                process = started
                if (started.awaitExit(config.startupGraceMillis)) {
                    throw IOException(
                        "Privileged HEV provider exited during startup with code " + started.exitCodeOrNull()
                    )
                }
                if (!started.isAlive()) throw IOException("Privileged HEV provider did not keep HEV running")
                return HevSocksTunnel(config, endpoint, socketMark, started, proxySession)
            } catch (failure: Throwable) {
                process?.let { runCatching { it.close() } }
                runCatching { proxySession.close() }
                throw failure
            }
        }

        private fun normalizeLoopbackEndpoint(session: ProxyEngineSession): SocksEndpoint {
            val source = session.host
            val host = when {
                source.equals("localhost", ignoreCase = true) -> "127.0.0.1"
                isHevLoopback(source) -> source
                parseHevIpv6(source)?.isLoopbackAddress == true -> "::1"
                else -> throw IllegalArgumentException("HEV requires a local SOCKS endpoint on 127.0.0.0/8 or ::1")
            }
            return SocksEndpoint(host, session.port)
        }
    }
}

internal fun isHevLoopback(host: String): Boolean =
    host == "::1" || parseHevIpv4(host)?.first() == 127

private val IPV4_OCTET = Regex("0|[1-9][0-9]{0,2}")

internal fun parseHevIpv4(value: String): List<Int>? {
    val octets = value.split('.')
    if (octets.size != 4) return null
    return octets.map { octet ->
        if (!IPV4_OCTET.matches(octet)) return null
        octet.toInt().takeIf { it <= 255 } ?: return null
    }
}

internal fun parseHevIpv6(value: String): Inet6Address? {
    if (value.length > 45 || ':' !in value || !value.all { it in "0123456789abcdefABCDEF:." }) return null
    return runCatching { InetAddress.getByName(value) as? Inet6Address }.getOrNull()
}
