package ru.ozero.singboxfmt

import java.io.EOFException
import java.io.IOException
import java.net.ProtocolException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateException
import java.util.concurrent.CancellationException
import javax.net.ssl.SSLException

enum class SubscriptionRoutePolicy { DIRECT_ONLY, DIRECT_THEN_PROXY, PROXY_ONLY }

/** One refresh, including its no-cache confirmation, may switch to one session-bound client. */
class SubscriptionDownloadRoute<C : Any>(
    private val direct: C,
    private val policy: () -> SubscriptionRoutePolicy,
    private val verifiedTls: Boolean,
    private val activeProxy: (C) -> C?,
    private val responseFailure: (Throwable) -> Boolean,
) {
    private var session: C? = null

    fun initial(): C {
        val allowed = policy()
        session?.let {
            if (allowed == SubscriptionRoutePolicy.DIRECT_ONLY) throw IOException("Subscription route revoked")
            return it
        }
        if (allowed != SubscriptionRoutePolicy.PROXY_ONLY) return direct
        return bindSession() ?: throw IOException("No permitted subscription route")
    }

    fun retry(failure: IOException): C {
        if (session != null || policy() != SubscriptionRoutePolicy.DIRECT_THEN_PROXY) throw failure
        if (!failure.isTransportFailure(responseFailure)) throw failure
        return bindSession() ?: throw failure
    }

    private fun bindSession(): C? {
        if (!verifiedTls) return null
        return activeProxy(direct)?.also { session = it }
    }
}

private fun IOException.isTransportFailure(responseFailure: (Throwable) -> Boolean): Boolean {
    val causes = mutableSetOf<Throwable>()
    var current: Throwable? = this
    while (current != null) {
        if (!causes.add(current) || responseFailure(current)) return false
        when (current) {
            is SSLException,
            is CertificateException,
            is CertPathValidatorException,
            is CancellationException -> return false
        }
        current = current.cause
    }
    return causes.any {
        it is UnknownHostException ||
            it is SocketTimeoutException ||
            it is SocketException ||
            it is EOFException ||
            (it is ProtocolException && it.message == "unexpected end of stream")
    }
}
