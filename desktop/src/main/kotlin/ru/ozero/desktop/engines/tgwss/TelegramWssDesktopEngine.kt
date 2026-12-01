package ru.ozero.desktop.engines.tgwss

import okhttp3.Dns
import org.json.JSONObject
import ru.ozero.desktop.vpn.core.DesktopProxyEngine
import ru.ozero.desktop.vpn.core.ProxyEngineSession
import java.net.Socket
import ru.ozero.desktop.vpn.linux.LinuxTelegramUnderlayRelay

/**
 * Desktop TGWSS proxy adapter.
 *
 * Requires an already running WARP SOCKS endpoint. The injected socket guard must bind direct
 * Telegram WSS sockets to the physical uplink or otherwise keep them outside Ozero's tunnel.
 */
class TelegramWssDesktopEngine(
    private val directSocketGuard: (Socket) -> Boolean,
    private val dns: Dns = Dns.SYSTEM,
) : DesktopProxyEngine {
    override val id: String = "tgwss"

    override fun start(configJson: String): ProxyEngineSession {
        require(configJson.length <= MAX_CONFIG_LENGTH) { "TGWSS config is too large" }
        val config = JSONObject(configJson)
        val warpPort = config.optInt(KEY_WARP_SOCKS_PORT, -1)
        val listenPort = config.optInt(KEY_LISTEN_PORT, DEFAULT_LISTEN_PORT)
        require(warpPort in 1..MAX_PORT) {
            "TGWSS requires a running WARP SOCKS endpoint in '$KEY_WARP_SOCKS_PORT'"
        }
        require(listenPort in 0..MAX_PORT) { "Invalid TGWSS listen port" }
        require(listenPort == 0 || listenPort != warpPort) {
            "TGWSS listen port must differ from the WARP SOCKS port"
        }

        val underlayRelay = if (System.getProperty("os.name").startsWith("Linux", ignoreCase = true)) {
            LinuxTelegramUnderlayRelay().start()
        } else {
            null
        }
        val proxy = try {
            TelegramWssProxy(
                warpPort = warpPort,
                dns = dns,
                protectSocket = directSocketGuard,
                directSocketFactory = underlayRelay?.socketFactory(),
            )
        } catch (failure: Throwable) {
            runCatching { underlayRelay?.close() }.onFailure(failure::addSuppressed)
            throw failure
        }
        try {
            val readyPort = proxy.start(listenPort)
            val exitSignal = proxy.exitSignal()
                ?: throw IllegalStateException("TGWSS listener did not expose an exit signal")
            return ProxyEngineSession(
                "127.0.0.1",
                readyPort,
                onExit = exitSignal,
            ) {
                try {
                    proxy.close()
                } finally {
                    underlayRelay?.close()
                }
            }
        } catch (failure: Throwable) {
            runCatching { proxy.close() }
            runCatching { underlayRelay?.close() }.onFailure(failure::addSuppressed)
            throw failure
        }
    }

    private companion object {
        const val KEY_WARP_SOCKS_PORT = "warpSocksPort"
        const val KEY_LISTEN_PORT = "socksPort"
        const val DEFAULT_LISTEN_PORT = 0
        const val MAX_PORT = 65_535
        const val MAX_CONFIG_LENGTH = 16_384
    }
}
