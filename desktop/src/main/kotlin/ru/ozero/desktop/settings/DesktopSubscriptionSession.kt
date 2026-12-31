package ru.ozero.desktop.settings

import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.EventListener
import okhttp3.OkHttpClient

/** A session owner must cancel registered calls on loss and reject registration after loss. */
interface DesktopSubscriptionSession {
    val port: Int
    fun register(cancel: () -> Unit): Boolean
    fun unregister(cancel: () -> Unit)
}

internal fun DesktopSubscriptionSession.bind(client: OkHttpClient): OkHttpClient? {
    val sessionPort = port.takeIf { it in 1..65535 } ?: return null
    return client.newBuilder()
        .proxy(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", sessionPort)))
        .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
        .retryOnConnectionFailure(false)
        .eventListenerFactory { SessionListener(this, it) }
        .build()
}

private class SessionListener(private val session: DesktopSubscriptionSession, call: Call) : EventListener() {
    private val cancel: () -> Unit = { call.cancel() }

    override fun callStart(call: Call) {
        if (!session.register(cancel)) call.cancel()
    }

    override fun callEnd(call: Call) = session.unregister(cancel)

    override fun callFailed(call: Call, ioe: IOException) = session.unregister(cancel)
}

/** One verified publication of the listener, even if a later session reuses the same port. */
internal class VerifiedSubscriptionSession(override val port: Int) : DesktopSubscriptionSession {
    private val callbacks = mutableSetOf<() -> Unit>()
    private var valid = true

    override fun register(cancel: () -> Unit): Boolean = synchronized(callbacks) {
        if (valid) callbacks.add(cancel)
        valid
    }

    override fun unregister(cancel: () -> Unit) {
        synchronized(callbacks) { callbacks.remove(cancel) }
    }

    fun invalidate() {
        val pending = synchronized(callbacks) {
            valid = false
            callbacks.toList().also { callbacks.clear() }
        }
        pending.forEach { cancel -> runCatching { cancel() } }
    }
}
