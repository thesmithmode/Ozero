package ru.ozero.desktop.vpn.core

internal class DesktopLocalSocksEndpoint private constructor(
    val host: String,
    val port: Int,
) {
    init {
        require(host == LOOPBACK_HOST) { "Desktop local SOCKS endpoint must use IPv4 loopback" }
        require(port in 1..65_535) { "Desktop local SOCKS endpoint port is invalid" }
    }

    companion object {
        fun from(session: ProxyEngineSession): DesktopLocalSocksEndpoint {
            require(session.host == LOOPBACK_HOST) { "Desktop local SOCKS endpoint must report IPv4 loopback" }
            return DesktopLocalSocksEndpoint(LOOPBACK_HOST, session.port)
        }

        private const val LOOPBACK_HOST = "127.0.0.1"
    }
}

internal class DesktopLocalProxySession internal constructor(
    private val engine: DesktopLoopbackOnlyProxyEngine,
    private val proxySession: ProxyEngineSession,
    val endpoint: DesktopLocalSocksEndpoint,
) : AutoCloseable {
    private var proxyClosed = false
    private var engineClosed = false

    @Synchronized
    fun isAlive(): Boolean = !proxyClosed && proxySession.isAlive()

    @Synchronized
    override fun close() {
        var failure: Throwable? = null
        if (!proxyClosed) {
            try {
                proxySession.close()
                proxyClosed = true
            } catch (closeFailure: Throwable) {
                failure = closeFailure
            }
        }
        if (!engineClosed) {
            try {
                (engine as? AutoCloseable)?.close()
                engineClosed = true
            } catch (closeFailure: Throwable) {
                failure = combineFailures(failure, closeFailure)
            }
        }
        failure?.let { throw it }
    }

    private fun combineFailures(failure: Throwable?, closeFailure: Throwable): Throwable {
        if (failure == null) return closeFailure
        if (failure !== closeFailure) failure.addSuppressed(closeFailure)
        return failure
    }
}

internal object DesktopLocalProxyRuntime {
    fun start(engine: DesktopLoopbackOnlyProxyEngine, configJson: String): DesktopLocalProxySession {
        var proxySession: ProxyEngineSession? = null
        try {
            proxySession = engine.start(configJson)
            val endpoint = DesktopLocalSocksEndpoint.from(proxySession)
            return DesktopLocalProxySession(engine, proxySession, endpoint)
        } catch (failure: Throwable) {
            closeAfterFailure(failure) { proxySession?.close() }
            closeAfterFailure(failure) { (engine as? AutoCloseable)?.close() }
            throw failure
        }
    }

    private inline fun closeAfterFailure(failure: Throwable, close: () -> Unit) {
        try {
            close()
        } catch (closeFailure: Throwable) {
            if (failure !== closeFailure) failure.addSuppressed(closeFailure)
        }
    }
}
