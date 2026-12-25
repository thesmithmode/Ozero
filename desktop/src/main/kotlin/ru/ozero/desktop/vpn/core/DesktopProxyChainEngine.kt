package ru.ozero.desktop.vpn.core

import java.util.concurrent.CompletableFuture
import org.json.JSONArray
import org.json.JSONObject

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
        fun withSocksUpstream(configJson: String, host: String, port: Int): String {
            require(host == "127.0.0.1" || host == "::1") { "Chain upstream must be loopback" }
            require(port in 1..65_535) { "Chain upstream port is invalid" }
            val root = JSONObject(configJson)
            val outbounds = root.opt("outbounds") as? JSONArray
                ?: throw IllegalArgumentException("sing-box outbounds must be an array")
            var changed = 0
            for (index in 0 until outbounds.length()) {
                val outbound = outbounds.opt(index) as? JSONObject
                    ?: throw IllegalArgumentException("sing-box outbound entries must be objects")
                val type = outbound.optString("type")
                if (type in DIRECT_TYPES || !outbound.has("server") || outbound.has("detour")) continue
                outbound.put("detour", UPSTREAM_TAG)
                changed++
            }
            require(changed > 0) { "sing-box profile has no proxy outbound to chain" }
            outbounds.put(
                JSONObject()
                    .put("type", "socks")
                    .put("tag", UPSTREAM_TAG)
                    .put("server", host)
                    .put("server_port", port),
            )
            return root.toString()
        }

        private const val UPSTREAM_TAG = "ozero-chain-upstream"
        private val DIRECT_TYPES = setOf("direct", "block", "dns", "selector", "urltest")
    }
}
