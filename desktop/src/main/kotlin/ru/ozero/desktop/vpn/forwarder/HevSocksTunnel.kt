package ru.ozero.desktop.vpn.forwarder

import ru.ozero.desktop.vpn.core.ProxyEngineSession
import java.io.IOException
import java.net.Inet6Address
import java.net.InetAddress
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

enum class HevSocksUdpMode(val yamlValue: String) {
    TCP("tcp"),
    UDP("udp"),
}

data class HevSocksTunnelConfig(
    val interfaceName: String = "ozero",
    val mtu: Int = 1500,
    val ipv4Address: String = "198.18.0.1",
    val ipv6Address: String? = null,
    val udpMode: HevSocksUdpMode = HevSocksUdpMode.UDP,
    val wintunRingCapacityBytes: Long = 4_194_304,
    val startupGraceMillis: Long = 250,
) {
    init {
        require(interfaceName.matches(Regex("[A-Za-z0-9_.-]{1,15}"))) {
            "Tunnel interface name must be 1 to 15 ASCII letters, digits, '.', '_' or '-'"
        }
        require(mtu in 576..9000) { "Tunnel MTU must be between 576 and 9000" }
        require(isIpv4Literal(ipv4Address)) { "HEV tunnel IPv4 address must be a numeric IPv4 address" }
        require(ipv6Address == null || isIpv6Literal(ipv6Address)) {
            "HEV tunnel IPv6 address must be a numeric IPv6 address"
        }
        require(
            wintunRingCapacityBytes in 131_072L..67_108_864L &&
                wintunRingCapacityBytes and (wintunRingCapacityBytes - 1L) == 0L
        ) { "Wintun ring capacity must be a power of two from 131072 to 67108864 bytes" }
        require(startupGraceMillis in 0L..5_000L) { "Startup grace must be between 0 and 5000 ms" }
    }
}

data class SocksEndpoint(val host: String, val port: Int) {
    init {
        require(host.isNotBlank())
        require(port in 1..65_535)
    }
}

data class HevProcessInvocation(
    val executable: Path,
    val configFile: Path,
    val workingDirectory: Path,
    val outputLogFile: Path,
)

fun interface HevPrivilegedRunner {
    fun start(invocation: HevProcessInvocation): Process
}

class HevSocksTunnel private constructor(
    val config: HevSocksTunnelConfig,
    val proxyEndpoint: SocksEndpoint,
    val socketMark: Int?,
    val logFile: Path,
    private val process: Process,
    private val proxySession: ProxyEngineSession,
    private val sessionDirectory: Path,
) : AutoCloseable {
    private val closing = AtomicBoolean(false)
    private val resourcesReleased = AtomicBoolean(false)

    val interfaceName: String get() = config.interfaceName
    val processExit = process.onExit()

    init {
        processExit.thenRun { releaseOwnedResources() }
    }

    fun isProcessAlive(): Boolean = !closing.get() && process.isAlive

    fun exitCodeOrNull(): Int? = if (process.isAlive) null else process.exitValue()

    override fun close() {
        if (!closing.compareAndSet(false, true)) return
        var failure: Throwable? = null
        try {
            if (process.isAlive) process.destroy()
            if (process.isAlive && !process.waitFor(STOP_GRACE_SECONDS, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                process.waitFor(FORCED_STOP_WAIT_SECONDS, TimeUnit.SECONDS)
            }
        } catch (interrupted: InterruptedException) {
            process.destroyForcibly()
            Thread.currentThread().interrupt()
            failure = interrupted
        } catch (stopFailure: Throwable) {
            failure = stopFailure
        }
        try {
            releaseOwnedResources()
        } catch (releaseFailure: Throwable) {
            if (failure == null) failure = releaseFailure else failure.addSuppressed(releaseFailure)
        }
        failure?.let { throw it }
    }

    private fun releaseOwnedResources() {
        if (!resourcesReleased.compareAndSet(false, true)) return
        var failure: Throwable? = null
        try {
            proxySession.close()
        } catch (closeFailure: Throwable) {
            failure = closeFailure
        }
        try {
            Files.deleteIfExists(sessionDirectory.resolve(CONFIG_FILE))
            Files.deleteIfExists(logFile)
            Files.deleteIfExists(sessionDirectory)
        } catch (cleanupFailure: Throwable) {
            if (failure == null) failure = cleanupFailure else failure.addSuppressed(cleanupFailure)
        }
        failure?.let { throw it }
    }

    companion object {
        private const val CONFIG_FILE = "hev.yml"
        private const val STOP_GRACE_SECONDS = 2L
        private const val FORCED_STOP_WAIT_SECONDS = 1L
        private const val LINUX_SOCKET_MARK = 438

        fun start(
            proxySession: ProxyEngineSession,
            config: HevSocksTunnelConfig = HevSocksTunnelConfig(),
            privilegedRunner: HevPrivilegedRunner? = null,
        ): HevSocksTunnel {
            var sessionDirectory: Path? = null
            var process: Process? = null
            try {
                val endpoint = normalizeLoopbackEndpoint(proxySession)
                val linux = isLinux()
                require(!linux || privilegedRunner != null) {
                    "Linux HEV requires an explicit privileged runner with CAP_NET_ADMIN and /dev/net/tun access"
                }
                val runtime = HevRuntimeResolver.resolve()
                sessionDirectory = HevRuntimeResolver.sessionDirectory()
                val configPath = sessionDirectory.resolve(CONFIG_FILE)
                val logPath = sessionDirectory.resolve("hev.log")
                val socketMark = if (linux) LINUX_SOCKET_MARK else null

                Files.writeString(
                    configPath,
                    createYaml(config, endpoint, socketMark, runtime.wintunDll != null),
                    StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE,
                )
                HevRuntimeResolver.setPrivateFile(configPath)
                Files.createFile(logPath)
                HevRuntimeResolver.setPrivateFile(logPath)

                val invocation = HevProcessInvocation(
                    executable = runtime.executable,
                    configFile = configPath,
                    workingDirectory = runtime.executable.parent,
                    outputLogFile = logPath,
                )
                process = privilegedRunner?.start(invocation) ?: ProcessBuilder(
                    runtime.executable.toString(),
                    configPath.toString(),
                )
                    .directory(runtime.executable.parent.toFile())
                    .redirectErrorStream(true)
                    .redirectOutput(logPath.toFile())
                    .start()
                if (process.waitFor(config.startupGraceMillis, TimeUnit.MILLISECONDS)) {
                    throw IOException("HEV exited during startup with code " + process.exitValue())
                }

                return HevSocksTunnel(
                    config = config,
                    proxyEndpoint = endpoint,
                    socketMark = socketMark,
                    logFile = logPath,
                    process = process,
                    proxySession = proxySession,
                    sessionDirectory = sessionDirectory,
                )
            } catch (failure: Throwable) {
                process?.let { runCatching { if (it.isAlive) it.destroyForcibly() } }
                runCatching { proxySession.close() }
                sessionDirectory?.let { directory ->
                    runCatching { Files.deleteIfExists(directory.resolve(CONFIG_FILE)) }
                    runCatching { Files.deleteIfExists(directory.resolve("hev.log")) }
                    runCatching { Files.deleteIfExists(directory) }
                }
                throw failure
            }
        }

        private fun createYaml(
            config: HevSocksTunnelConfig,
            endpoint: SocksEndpoint,
            socketMark: Int?,
            windows: Boolean,
        ): String = buildString {
            appendLine("tunnel:")
            appendLine("  name: " + yamlQuote(config.interfaceName))
            appendLine("  mtu: " + config.mtu)
            appendLine("  ipv4: " + yamlQuote(config.ipv4Address))
            config.ipv6Address?.let { appendLine("  ipv6: " + yamlQuote(it)) }
            appendLine()
            appendLine("socks5:")
            appendLine("  address: " + yamlQuote(endpoint.host))
            appendLine("  port: " + endpoint.port)
            appendLine("  udp: " + yamlQuote(config.udpMode.yamlValue))
            socketMark?.let { appendLine("  mark: " + it) }
            if (windows) {
                appendLine()
                appendLine("misc:")
                appendLine("  wintun-ring-capacity: " + config.wintunRingCapacityBytes)
            }
        }

        private fun yamlQuote(value: String): String = "'" + value.replace("'", "''") + "'"

        private fun normalizeLoopbackEndpoint(session: ProxyEngineSession): SocksEndpoint {
            val host = when {
                session.host.equals("localhost", ignoreCase = true) -> "127.0.0.1"
                isIpv4Literal(session.host) && session.host.substringBefore('.') == "127" -> session.host
                isIpv6Literal(session.host) && runCatching {
                    (InetAddress.getByName(session.host) as Inet6Address).isLoopbackAddress
                }.getOrDefault(false) -> "::1"
                else -> throw IllegalArgumentException(
                    "HEV requires a local SOCKS endpoint on 127.0.0.0/8 or ::1"
                )
            }
            return SocksEndpoint(host, session.port)
        }

        private fun isLinux(): Boolean =
            System.getProperty("os.name").startsWith("Linux", ignoreCase = true)
    }
}

private fun isIpv4Literal(value: String): Boolean {
    val octets = value.split('.')
    return octets.size == 4 && octets.all { octet ->
        octet.matches(Regex("0|[1-9][0-9]{0,2}")) && octet.toIntOrNull()?.let { it in 0..255 } == true
    }
}

private fun isIpv6Literal(value: String): Boolean {
    if (':' !in value || !value.all { it in "0123456789abcdefABCDEF:." }) return false
    return runCatching { InetAddress.getByName(value) is Inet6Address }.getOrDefault(false)
}
