package ru.ozero.desktop.engines.singbox

import java.net.InetSocketAddress
import java.net.Socket
import java.nio.file.Path
import ru.ozero.desktop.vpn.core.DesktopProxyEngine
import ru.ozero.desktop.vpn.core.ProxyEngineSession

/**
 * Runs the external sing-box CLI and exposes its configured loopback SOCKS inbound.
 *
 * [configJson] must contain a SOCKS inbound bound to [socksHost]:[socksPort]. The class
 * returns a session only after a SOCKS5 no-auth handshake succeeds. This is proxy readiness,
 * not proof that an OS packet tunnel is active.
 */
class SingboxDesktopProxyEngine(
    executable: Path,
    private val privateDataDirectory: Path,
    private val socksPort: Int,
    private val socksHost: String = "127.0.0.1",
    startupTimeoutMillis: Long = 10_000,
) : DesktopProxyEngine, AutoCloseable {
    override val id: String = "singbox"

    private val runtime = DesktopSingboxProcess(executable)
    private val startupTimeoutMillis = startupTimeoutMillis.also {
        require(it > 0) { "Startup timeout must be positive" }
    }

    @Volatile
    private var sessionActive = false

    init {
        require(socksHost == "127.0.0.1") {
            "The desktop sing-box proxy must bind to 127.0.0.1."
        }
        require(socksPort in 1..65_535) { "SOCKS port must be between 1 and 65535" }
    }

    @Synchronized
    override fun start(configJson: String): ProxyEngineSession {
        if (sessionActive && runtime.state() !is DesktopSingboxProcess.State.ProcessRunning) {
            sessionActive = false
        }
        check(!sessionActive) { "sing-box proxy is already running" }
        val processState = runtime.start(configJson, privateDataDirectory)
        check(processState is DesktopSingboxProcess.State.ProcessRunning) {
            "sing-box did not start: $processState"
        }

        try {
            awaitSocksReady()
        } catch (error: Exception) {
            runCatching { stopRuntime() }.onFailure(error::addSuppressed)
            throw IllegalStateException("sing-box SOCKS proxy did not become ready.", error)
        }
        sessionActive = true

        return ProxyEngineSession(socksHost, socksPort, onExit = runtime.exitSignal()) {
            synchronized(this) {
                stopRuntime()
            }
        }
    }

    @Synchronized
    override fun close() {
        stopRuntime()
    }

    private fun stopRuntime() {
        val state = runtime.stop()
        check(state is DesktopSingboxProcess.State.Stopped) {
            "sing-box process did not stop cleanly."
        }
        sessionActive = false
    }

    private fun awaitSocksReady() {
        val deadline = System.nanoTime() + startupTimeoutMillis * 1_000_000
        while (System.nanoTime() < deadline) {
            if (runtime.state() !is DesktopSingboxProcess.State.ProcessRunning) {
                throw IllegalStateException("sing-box process exited before SOCKS readiness.")
            }
            if (probeSocks()) return
            try {
                Thread.sleep(PROBE_INTERVAL_MILLIS)
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                throw IllegalStateException("Interrupted while waiting for sing-box readiness.", interrupted)
            }
        }
        throw IllegalStateException("Timed out waiting for sing-box SOCKS readiness.")
    }

    private fun probeSocks(): Boolean = runCatching {
        Socket().use { socket ->
            socket.soTimeout = SOCKET_TIMEOUT_MILLIS
            socket.connect(InetSocketAddress(socksHost, socksPort), SOCKET_TIMEOUT_MILLIS)
            socket.getOutputStream().write(SOCKS5_NO_AUTH_GREETING)
            socket.getOutputStream().flush()
            val input = socket.getInputStream()
            val version = input.read()
            val method = input.read()
            version == SOCKS5_VERSION && method == SOCKS5_NO_AUTH_VALUE
        }
    }.getOrDefault(false)

    companion object {
        private const val SOCKET_TIMEOUT_MILLIS = 250
        private const val PROBE_INTERVAL_MILLIS = 100L
        private const val SOCKS5_VERSION = 5
        private const val SOCKS5_NO_AUTH_VALUE = 0
        private val SOCKS5_NO_AUTH_GREETING = byteArrayOf(5, 1, 0)
    }
}
