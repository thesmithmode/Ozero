package ru.ozero.desktop.engines.tgwss

import okhttp3.Dns
import org.json.JSONObject
import ru.ozero.desktop.vpn.core.DesktopProxyEngine
import ru.ozero.desktop.vpn.core.ProxyEngineSession
import ru.ozero.desktop.vpn.linux.LinuxTelegramRelayStartupFailure
import ru.ozero.desktop.vpn.linux.LinuxTelegramUnderlayRelay
import ru.ozero.desktop.vpn.routing.DnsOverHttpsUpstreamResolver
import ru.ozero.desktop.vpn.windows.WindowsTelegramUnderlayRelay
import java.net.Socket
import javax.net.SocketFactory

/**
 * Desktop TGWSS proxy adapter.
 *
 * Requires an already running WARP SOCKS endpoint. The injected socket guard must bind direct
 * Telegram WSS sockets to the physical uplink or otherwise keep them outside Ozero's tunnel.
 */
class TelegramWssDesktopEngine internal constructor(
    private val directSocketGuard: (Socket) -> Boolean,
    dns: Dns?,
    private val startLinuxUnderlay: () -> LinuxTelegramUnderlayRelay.Session,
) : DesktopProxyEngine {
    constructor(directSocketGuard: (Socket) -> Boolean, dns: Dns? = null) :
        this(directSocketGuard, dns, { LinuxTelegramUnderlayRelay().start() })

    private val suppliedDns: Dns? = dns
    private var pendingCleanup: TelegramWssOwnedResources? = null
    private var activeResources: TelegramWssOwnedResources? = null

    override val id: String = "tgwss"

    /** Retry cleanup after a failed start or a failed session close. */
    @Synchronized
    fun closeOwnedResources() {
        pendingCleanup?.let {
            it.close()
            pendingCleanup = null
        }
        activeResources?.let {
            it.close()
            activeResources = null
        }
    }

    @Synchronized
    override fun start(configJson: String): ProxyEngineSession {
        pendingCleanup?.let {
            it.close()
            pendingCleanup = null
        }
        check(activeResources == null) { "Previous TGWSS runtime is still owned" }
        require(configJson.length <= MAX_CONFIG_LENGTH) { "TGWSS config is too large" }
        val config = JSONObject(configJson)
        val warpPort = config.optInt(KEY_WARP_SOCKS_PORT, -1)
        val warpUsername = config.optString(KEY_WARP_SOCKS_USERNAME).takeIf(String::isNotBlank)
        val warpPassword = config.optString(KEY_WARP_SOCKS_PASSWORD).takeIf(String::isNotBlank)
        val listenPort = config.optInt(KEY_LISTEN_PORT, DEFAULT_LISTEN_PORT)
        require(warpPort in 1..MAX_PORT) {
            "TGWSS requires a running WARP SOCKS endpoint in '$KEY_WARP_SOCKS_PORT'"
        }
        require(
            warpUsername?.matches(Regex("[A-Za-z0-9_-]{1,255}")) == true &&
                warpPassword?.matches(Regex("[A-Za-z0-9_-]{1,255}")) == true
        ) { "TGWSS requires per-session WARP SOCKS credentials" }
        require(listenPort in 0..MAX_PORT) { "Invalid TGWSS listen port" }
        require(listenPort == 0 || listenPort != warpPort) {
            "TGWSS listen port must differ from the WARP SOCKS port"
        }

        val owned = TelegramWssOwnedResources()
        try {
            val directSocketFactory = openUnderlay(owned)
            val proxy = TelegramWssProxy(
                warpPort = warpPort,
                warpUsername = warpUsername,
                warpPassword = warpPassword,
                dns = suppliedDns ?: telegramWssDns(
                    DnsOverHttpsUpstreamResolver(
                        socketFactory = WarpSocksSocketFactory(
                            warpPort,
                            checkNotNull(warpUsername),
                            checkNotNull(warpPassword),
                        ),
                        ipv4Only = true,
                    ).also { owned.dnsTransport = it },
                ),
                protectSocket = directSocketGuard,
                directSocketFactory = directSocketFactory,
            ).also { owned.proxy = it }
            val readyPort = proxy.start(listenPort)
            val exitSignal = proxy.exitSignal()
                ?: throw IllegalStateException("TGWSS listener did not expose an exit signal")
            return ProxyEngineSession(
                "127.0.0.1",
                readyPort,
                onExit = exitSignal,
            ) {
                synchronized(this) {
                    owned.close()
                    if (activeResources === owned) activeResources = null
                }
            }.also { activeResources = owned }
        } catch (failure: Throwable) {
            try {
                owned.close()
            } catch (cleanupFailure: Throwable) {
                pendingCleanup = owned
                failure.addSuppressed(cleanupFailure)
            }
            throw failure
        }
    }

    private fun openUnderlay(owned: TelegramWssOwnedResources): SocketFactory? = when {
        System.getProperty("os.name").startsWith("Linux", ignoreCase = true) -> {
            val session = try {
                startLinuxUnderlay()
            } catch (failure: LinuxTelegramRelayStartupFailure) {
                owned.underlay = failure.pendingCleanup
                throw failure
            }
            owned.underlay = session
            session.socketFactory()
        }
        System.getProperty("os.name").startsWith("Windows", ignoreCase = true) -> {
            val session = WindowsTelegramUnderlayRelay().start()
            owned.underlay = session
            session.socketFactory()
        }
        else -> null
    }

    private companion object {
        const val KEY_WARP_SOCKS_PORT = "warpSocksPort"
        const val KEY_WARP_SOCKS_USERNAME = "warpSocksUsername"
        const val KEY_WARP_SOCKS_PASSWORD = "warpSocksPassword"
        const val KEY_LISTEN_PORT = "socksPort"
        const val DEFAULT_LISTEN_PORT = 0
        const val MAX_PORT = 65_535
        const val MAX_CONFIG_LENGTH = 16_384
    }
}

/** Telegram underlay destinations and their WARP DNS bootstrap use IPv4. */
internal fun telegramWssDns(resolver: DnsOverHttpsUpstreamResolver): Dns =
    resolver.asOkHttpDns(ipv6Enabled = false)

/** Close the proxy before its physical underlay, retaining failed resources for a retry. */
internal class TelegramWssOwnedResources : AutoCloseable {
    var proxy: AutoCloseable? = null
    var underlay: AutoCloseable? = null
    var dnsTransport: AutoCloseable? = null

    @Synchronized
    override fun close() {
        proxy?.close()
        proxy = null
        dnsTransport?.close()
        dnsTransport = null
        underlay?.close()
        underlay = null
    }
}
