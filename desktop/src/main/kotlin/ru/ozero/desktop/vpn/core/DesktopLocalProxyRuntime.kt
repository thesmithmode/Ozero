package ru.ozero.desktop.vpn.core

data class DesktopLocalSocksEndpoint private constructor(
    val host: String,
    val port: Int,
) {
    companion object {
        fun from(session: ProxyEngineSession): DesktopLocalSocksEndpoint {
            require(session.host == LOOPBACK_HOST) { "Desktop local SOCKS endpoint must bind to IPv4 loopback" }
            return DesktopLocalSocksEndpoint(LOOPBACK_HOST, session.port)
        }

        private const val LOOPBACK_HOST = "127.0.0.1"
    }
}

class DesktopLocalProxySession internal constructor(
    private val engine: DesktopProxyEngine,
    private val proxySession: ProxyEngineSession,
    val endpoint: DesktopLocalSocksEndpoint,
) : AutoCloseable {
    private var proxyClosed = false
    private var engineClosed = false

    @Synchronized
    fun isAlive(): Boolean = !proxyClosed && proxySession.isAlive()

    @Synchronized
    override fun close() {
        if (!proxyClosed) {
            proxySession.close()
            proxyClosed = true
        }
        if (!engineClosed) {
            (engine as? AutoCloseable)?.close()
            engineClosed = true
        }
    }
}

object DesktopLocalProxyRuntime {
    fun start(engine: DesktopProxyEngine, configJson: String): DesktopLocalProxySession {
        var proxySession: ProxyEngineSession? = null
        try {
            proxySession = engine.start(configJson)
            val endpoint = DesktopLocalSocksEndpoint.from(proxySession)
            return DesktopLocalProxySession(engine, proxySession, endpoint)
        } catch (failure: Throwable) {
            var proxyClosed = proxySession == null
            try {
                proxySession?.close()
                proxyClosed = true
            } catch (closeFailure: Throwable) {
                failure.addSuppressed(closeFailure)
            }
            if (proxyClosed) {
                try {
                    (engine as? AutoCloseable)?.close()
                } catch (closeFailure: Throwable) {
                    failure.addSuppressed(closeFailure)
                }
            }
            throw failure
        }
    }
}
