package ru.ozero.desktop.engines.gfvpn

import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.URI
import java.net.UnknownHostException
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import javax.net.SocketFactory
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import ru.ozero.desktop.vpn.routing.DnsOverHttpsUpstreamResolver
import ru.ozero.desktop.vpn.routing.RouteInputs
import ru.ozero.desktop.vpn.routing.RoutingHostname
import ru.ozero.desktop.vpn.routing.UpstreamDnsCancellation

/** Subscription transport with pinned bootstrap DNS and normal TLS hostname verification. */
internal class GfVpnSecureHttp(
    timeout: Duration,
    private val maxBytes: Int,
    private val socketFactory: SocketFactory? = null,
    private val interceptor: Interceptor? = null,
    private val dnsFactory: (Boolean, UpstreamDnsCancellation) -> Dns = { ipv6Enabled, cancellation ->
        val secure = DnsOverHttpsUpstreamResolver(ipv4Only = !ipv6Enabled).asOkHttpDns(ipv6Enabled, cancellation)
        gfVpnBootstrapDns(secure)
    },
) {
    private val timeoutMillis = timeout.toMillis().also { require(it > 0) }
    private val client by lazy { client() }

    init {
        require(maxBytes in 1 until Int.MAX_VALUE)
    }

    private fun client(): OkHttpClient = OkHttpClient.Builder()
        .proxy(Proxy.NO_PROXY)
        .connectTimeout(timeoutMillis, TimeUnit.MILLISECONDS)
        .readTimeout(timeoutMillis, TimeUnit.MILLISECONDS)
        .callTimeout(timeoutMillis, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(false)
        .followRedirects(false)
        .followSslRedirects(false)
        .apply {
            if (socketFactory != null) {
                this.socketFactory(socketFactory)
            }
            if (interceptor != null) addInterceptor(interceptor)
        }
        .build()

    fun get(uri: URI, headers: Map<String, String>, ipv6Enabled: Boolean): String {
        val startedAtNanos = System.nanoTime()
        var target = GfVpnSources.requireHttpUri(uri.toString())
        val publicSource = GfVpnPublicSource.isPublicHttpUrl(target.toString())
        var forwardedHeaders = headers
        repeat(MAX_REDIRECTS + 1) { redirects ->
            requireTargetAddressFamily(target, ipv6Enabled)
            val request = Request.Builder().url(target.toString()).get()
                .header("User-Agent", GfVpnHttpClient.USER_AGENT)
                .apply { forwardedHeaders.forEach { (name, value) -> header(name, value) } }
                .build()
            val cancellation = UpstreamDnsCancellation()
            val dns = dnsFactory(ipv6Enabled, cancellation)
            val canRetryPublic = publicSource && headers.isEmpty()
            val requestClient = client.newBuilder()
                .dns(if (publicSource) publicSourceDns(dns) else dns)
                .retryOnConnectionFailure(canRetryPublic)
                .apply {
                    if (canRetryPublic) {
                        val remainingMillis = TimeUnit.NANOSECONDS.toMillis(remainingNanos(startedAtNanos))
                        val connectBudget = minOf(MAX_PUBLIC_CONNECT_MILLIS, (remainingMillis / 2).coerceAtLeast(1))
                        connectTimeout(connectBudget, TimeUnit.MILLISECONDS)
                    }
                }
                .build()
            val response = execute(requestClient.newCall(request), cancellation, startedAtNanos)
            if (response.code in REDIRECT_CODES) {
                val nextUrl = redirectUrl(target, response, redirects)
                val next = GfVpnSources.requireHttpUri(nextUrl.toString())
                if (publicSource) {
                    checkPublicRedirect(target, next)
                    requireSamePublicHost(request.url.host, next.host)
                }
                if (
                    request.url.scheme != nextUrl.scheme ||
                    request.url.host != nextUrl.host ||
                    request.url.port != nextUrl.port
                ) {
                    forwardedHeaders = forwardedHeaders.filter { (name, value) ->
                        name.equals("Cache-Control", ignoreCase = true) && value == "no-cache"
                    }
                }
                target = next
            } else {
                return response.body ?: emptyResponse()
            }
        }
        throw IOException("Слишком много перенаправлений")
    }

    private fun requireTargetAddressFamily(target: URI, ipv6Enabled: Boolean) {
        if (!ipv6Enabled && ':' in target.host.removeSurrounding("[", "]")) {
            throw IOException("IPv6 отключён")
        }
    }

    private fun requireSamePublicHost(currentHost: String, nextHost: String) {
        if (!currentHost.equals(nextHost, ignoreCase = true)) {
            throw IOException("Перенаправление публичного источника сменило адрес")
        }
    }

    private fun emptyResponse(): Nothing = throw IOException("Пустой ответ источника")

    private fun checkPublicRedirect(current: URI, next: URI) {
        if (!publicSourceRedirectAllowed(current, next)) {
            throw IOException("Небезопасное перенаправление публичного источника")
        }
    }

    private data class HttpResult(val code: Int, val url: HttpUrl, val location: String?, val body: String?)

    private fun redirectUrl(target: URI, response: HttpResult, redirects: Int): HttpUrl {
        if (redirects == MAX_REDIRECTS) throw IOException("Слишком много перенаправлений")
        val location = response.location ?: throw IOException("Нет адреса перенаправления")
        val nextUrl = response.url.resolve(location) ?: throw IOException("Некорректное перенаправление")
        val next = GfVpnSources.requireHttpUri(nextUrl.toString())
        checkRedirectScheme(target, next)
        return nextUrl
    }

    internal fun checkRedirectScheme(target: URI, next: URI) {
        if (target.scheme.equals("https", true) && !next.scheme.equals("https", true)) {
            throw IOException("Небезопасное перенаправление")
        }
    }

    private fun execute(call: Call, cancellation: UpstreamDnsCancellation, startedAtNanos: Long): HttpResult {
        if (Thread.currentThread().isInterrupted) throw IOException("Запрос прерван")
        if (remainingNanos(startedAtNanos) <= 0) {
            throw IOException("Время загрузки источника истекло")
        }
        val result = CompletableFuture<HttpResult>()
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                result.completeExceptionally(e)
            }

            override fun onResponse(call: Call, response: Response) {
                try {
                    result.complete(readResponse(response))
                } catch (failure: Exception) {
                    result.completeExceptionally(failure)
                }
            }
        })
        return awaitResponse(result, call, cancellation, startedAtNanos)
    }

    private fun awaitResponse(
        result: CompletableFuture<HttpResult>,
        call: Call,
        cancellation: UpstreamDnsCancellation,
        startedAtNanos: Long,
    ): HttpResult = try {
        val remaining = remainingNanos(startedAtNanos)
        requireRemainingTime(remaining)
        result.get(remaining, TimeUnit.NANOSECONDS).also {
            checkInterrupted()
        }
    } catch (failure: InterruptedException) {
        result.cancel(false)
        cancellation.cancel()
        call.cancel()
        Thread.currentThread().interrupt()
        throw IOException("Запрос прерван", failure)
    } catch (failure: TimeoutException) {
        result.cancel(false)
        cancellation.cancel()
        call.cancel()
        throw IOException("Время загрузки источника истекло", failure)
    } catch (failure: ExecutionException) {
        cancellation.cancel()
        throw IOException("Не удалось загрузить источник", failure.cause ?: failure)
    }

    private fun requireRemainingTime(remaining: Long) {
        if (remaining <= 0) throw TimeoutException()
    }

    private fun checkInterrupted() {
        if (Thread.currentThread().isInterrupted) throw IOException("Запрос прерван")
    }

    private fun remainingNanos(startedAtNanos: Long): Long =
        TimeUnit.MILLISECONDS.toNanos(timeoutMillis) - (System.nanoTime() - startedAtNanos)

    private fun readResponse(response: Response): HttpResult = response.use {
        val code = it.code
        val body = if (code in REDIRECT_CODES) {
            null
        } else {
            if (code !in 200..299) throw IOException("Сервер ответил HTTP " + code)
            val source = it.body ?: throw IOException("Пустой ответ источника")
            if (source.contentLength() > maxBytes) {
                throw IOException("Ответ источника слишком большой")
            }
            val bytes = source.byteStream().readNBytes(maxBytes + 1)
            if (bytes.size > maxBytes) throw IOException("Ответ источника слишком большой")
            String(bytes, Charsets.UTF_8)
        }
        HttpResult(code, it.request.url, it.header("Location"), body)
    }

    private companion object {
        const val MAX_REDIRECTS = 20
        const val MAX_PUBLIC_CONNECT_MILLIS = 3_000L
        val REDIRECT_CODES = setOf(300, 301, 302, 303, 307, 308)
    }
}

/** Numeric addresses are parsed locally; names use only the injected secure resolver. */
internal fun gfVpnBootstrapDns(secure: Dns): Dns = object : Dns {
    override fun lookup(hostname: String): List<InetAddress> = when {
        hostname.equals("localhost", ignoreCase = true) ->
            listOf(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
        RoutingHostname.isNumericCandidate(hostname) -> {
            val address = try {
                RouteInputs.ip(hostname)
            } catch (failure: IllegalArgumentException) {
                throw UnknownHostException("Некорректный IP источника").apply {
                    initCause(failure)
                }
            }
            listOf(InetAddress.getByName(address.literal))
        }
        else -> secure.lookup(hostname)
    }
}

/** The built-in public source may not redirect to an internal network or a different origin. */
internal fun publicSourceRedirectAllowed(uri: URI): Boolean = GfVpnPublicSource.isPublicHttpUrl(uri.toString())

internal fun publicSourceRedirectAllowed(current: URI, next: URI): Boolean =
    publicSourceRedirectAllowed(current) &&
        publicSourceRedirectAllowed(next) &&
        current.host.equals(next.host, ignoreCase = true) &&
        current.rawPath == next.rawPath

internal fun publicSourceDns(delegate: Dns): Dns = object : Dns {
    override fun lookup(hostname: String): List<InetAddress> {
        if (!hostname.equals("raw.githubusercontent.com", ignoreCase = true) &&
            !hostname.equals("warp-gen.cyb-portal.org", ignoreCase = true)
        ) {
            throw UnknownHostException("Unexpected public source hostname")
        }
        return delegate.lookup(hostname).filter { isPublicSourceAddress(it.hostAddress) }
            .takeIf { it.isNotEmpty() } ?: throw UnknownHostException("Public source has no public addresses")
    }
}
