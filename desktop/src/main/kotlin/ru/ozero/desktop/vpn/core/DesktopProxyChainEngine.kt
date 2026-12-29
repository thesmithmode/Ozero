package ru.ozero.desktop.vpn.core

import java.util.concurrent.CompletableFuture

class DesktopProxyChainEngine(
    private val head: DesktopProxyEngine,
    private val tail: DesktopProxyEngine,
    private val headConfigJson: String,
    private val tailConfigJson: String,
    private val ownedResources: List<AutoCloseable> = emptyList(),
) : DesktopProxyEngine, AutoCloseable {
    override val id: String = "${head.id}->${tail.id}"

    @Volatile
    private var headSession: ProxyEngineSession? = null

    @Volatile
    private var tailSession: ProxyEngineSession? = null

    @Synchronized
    override fun start(configJson: String): ProxyEngineSession {
        check(headSession == null && tailSession == null) { "Desktop proxy chain is already running" }
        val startedHead = head.start(headConfigJson)
        headSession = startedHead
        try {
            val chainedConfig = withSocksUpstream(tailConfigJson, startedHead.host, startedHead.port)
            val startedTail = tail.start(chainedConfig)
            tailSession = startedTail
            val exitSignal = CompletableFuture<Int>()
            startedHead.onExit?.whenComplete { code, failure ->
                if (failure != null) exitSignal.completeExceptionally(failure) else exitSignal.complete(code)
            }
            startedTail.onExit?.whenComplete { code, failure ->
                if (failure != null) exitSignal.completeExceptionally(failure) else exitSignal.complete(code)
            }
            return ProxyEngineSession(
                startedTail.host, startedTail.port, exitSignal,
                linuxByeDpiLeaseId = startedHead.linuxByeDpiLeaseId,
                realityVerificationFailed = startedTail.realityVerificationFailed,
            ) {
                synchronized(this) {
                    if (headSession === startedHead && tailSession === startedTail) stopSessions()
                }
            }
        } catch (failure: Throwable) {
            runCatching { stopSessions() }.onFailure(failure::addSuppressed)
            throw failure
        }
    }

    @Synchronized
    override fun close() {
        stopSessions()
        closeEngines()
    }

    @Synchronized
    private fun stopSessions() {
        val failures = listOfNotNull(tailSession, headSession)
            .mapNotNull { session -> runCatching(session::close).exceptionOrNull() }
        if (failures.isNotEmpty()) {
            val primaryFailure = failures.first()
            failures.drop(1).forEach(primaryFailure::addSuppressed)
            throw IllegalStateException("Desktop proxy chain cleanup failed", primaryFailure)
        }
        tailSession = null
        headSession = null
    }

    private fun closeEngines() {
        var failure: Throwable? = null
        listOf(tail, head).forEach { engine ->
            try {
                (engine as? AutoCloseable)?.close()
            } catch (closeFailure: Throwable) {
                if (failure == null) failure = closeFailure else failure?.addSuppressed(closeFailure)
            }
        }
        ownedResources.forEach { resource ->
            try {
                resource.close()
            } catch (closeFailure: Throwable) {
                if (failure == null) failure = closeFailure else failure?.addSuppressed(closeFailure)
            }
        }
        if (failure != null) throw IllegalStateException("Desktop proxy chain resource cleanup failed", failure)
    }

    companion object {
        fun withSocksUpstream(configJson: String, host: String, port: Int): String =
            DesktopProxyChainConfig.withSocksUpstream(configJson, host, port)
    }
}
