package ru.ozero.desktop.engines.gfvpn

import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeoutException
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.Response
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import org.json.JSONObject
import org.json.JSONTokener
import ru.ozero.desktop.engines.warp.WarpSocksSocketFactory
import ru.ozero.desktop.vpn.core.DesktopInternetVerifier
import ru.ozero.desktop.vpn.core.SocksCredentials

/** Verifies TLS and a recognized response through the authenticated runtime SOCKS listener. */
internal object GfVpnTrafficProbe {
    internal enum class Format { TRACE, DNS }

    internal data class Endpoint(val url: String, val format: Format, val remoteDns: Boolean = false)

    internal data class TestTrust(val factory: SSLSocketFactory, val manager: X509TrustManager)

    private val endpoints = listOf(
        Endpoint("https://1.1.1.1/cdn-cgi/trace", Format.TRACE),
        Endpoint("https://8.8.8.8/resolve?name=example.com&type=A", Format.DNS),
        Endpoint("https://www.cloudflare.com/cdn-cgi/trace", Format.TRACE, remoteDns = true),
        Endpoint("https://dns.google/resolve?name=example.com&type=A", Format.DNS, remoteDns = true),
    )

    fun verify(port: Int, credentials: SocksCredentials): Boolean = verify(port, credentials, endpoints)

    internal fun verifyWithin(
        port: Int,
        credentials: SocksCredentials,
        deadlineNanos: Long,
        runtimeExit: CompletableFuture<*>,
        isAlive: () -> Boolean,
    ): Boolean = verify(
        port, credentials, endpoints, deadlineNanos = deadlineNanos, runtimeExit = runtimeExit, isAlive = isAlive,
    )

    internal fun verify(
        port: Int,
        credentials: SocksCredentials,
        targets: List<Endpoint>,
        trust: TestTrust? = null,
        deadlineNanos: Long = Long.MAX_VALUE,
        runtimeExit: CompletableFuture<*>? = null,
        isAlive: () -> Boolean = { true },
    ): Boolean {
        return targets.any { target ->
            if (Thread.currentThread().isInterrupted) throw InterruptedException("gfVPN probe interrupted")
            if (runtimeExit?.isDone == true || !isAlive()) return false
            val remainingNanos = if (deadlineNanos == Long.MAX_VALUE) {
                Long.MAX_VALUE
            } else {
                deadlineNanos - System.nanoTime()
            }
            if (remainingNanos <= 0) return false
            val timeoutNanos = minOf(TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS), remainingNanos)
            val timeoutMillis = ((timeoutNanos - 1) / 1_000_000 + 1).coerceAtLeast(1)
            val url = target.url.toHttpUrlOrNull() ?: return@any false
            val numericHost = numericAddress(url.host) != null
            if (!url.isHttps || target.remoteDns == numericHost) return@any false
            val sockets = try {
                WarpSocksSocketFactory(
                    port, credentials.username, credentials.password,
                    remoteDestinationDomain = url.host.takeIf { target.remoteDns },
                )
            } catch (_: IllegalArgumentException) {
                return@any false
            }
            val builder = OkHttpClient.Builder()
                // Each probe owns one socket, including on cancellation. OkHttp 4 releases it
                // at Content-Length, which can precede HTTP/2 END_STREAM during our EOF check.
                .protocols(listOf(Protocol.HTTP_1_1))
                .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
                .socketFactory(sockets)
                .proxy(Proxy.NO_PROXY)
                .dns(object : Dns {
                    override fun lookup(hostname: String): List<InetAddress> {
                        if (hostname != url.host) throw UnknownHostException("Unexpected probe host")
                        // OkHttp requires an address, but the SOCKS factory sends the original
                        // domain as ATYP 3; this placeholder is never contacted or resolved.
                        val address = if (target.remoteDns) {
                            InetAddress.getByAddress(hostname, byteArrayOf(0, 0, 0, 0))
                        } else {
                            numericAddress(hostname) ?: throw UnknownHostException("Numeric address required")
                        }
                        return listOf(address)
                    }
                })
                .connectTimeout(timeoutMillis, TimeUnit.MILLISECONDS)
                .readTimeout(timeoutMillis, TimeUnit.MILLISECONDS)
                .callTimeout(timeoutMillis, TimeUnit.MILLISECONDS)
                .followRedirects(false)
                .followSslRedirects(false)
                .retryOnConnectionFailure(false)
            if (trust != null) builder.sslSocketFactory(trust.factory, trust.manager)
            val client = builder.build()
            try {
                val budget = if (deadlineNanos == Long.MAX_VALUE) {
                    timeoutNanos
                } else {
                    minOf(timeoutNanos, deadlineNanos - System.nanoTime())
                }
                if (budget <= 0) false else fetch(client, target, budget, runtimeExit) && isAlive()
            } finally {
                client.connectionPool.evictAll()
                client.dispatcher.executorService.shutdown()
            }
        }
    }

    private fun fetch(
        client: OkHttpClient,
        target: Endpoint,
        timeoutNanos: Long,
        runtimeExit: CompletableFuture<*>?,
    ): Boolean {
        val url = target.url.toHttpUrlOrNull() ?: return false
        if (!url.isHttps) return false
        val call = client.newCall(Request.Builder().url(url).header("Connection", "close").get().build())
        val result = CompletableFuture<Boolean>()
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                result.complete(false)
            }

            override fun onResponse(call: Call, response: Response) {
                val valid = try {
                    response.use {
                        if (it.code != 200) return@use false
                        val source = it.body?.source() ?: return@use false
                        if (source.request(MAX_BYTES + 1L)) return@use false
                        validResponse(target.format, source.readUtf8())
                    }
                } catch (_: IOException) {
                    false
                }
                result.complete(valid)
            }
        })
        return try {
            // A dead child cannot carry the current request. Wake the owner now and cancel
            // its call in finally, without retaining a callback on a long-lived process.
            val first = runtimeExit?.let { CompletableFuture.anyOf(result, it) } ?: result
            first.get(timeoutNanos, TimeUnit.NANOSECONDS) == true && runtimeExit?.isDone != true
        } catch (_: java.util.concurrent.ExecutionException) {
            false
        } catch (_: TimeoutException) {
            false
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            throw interrupted
        } finally {
            // Interrupting the owner cancels the socket instead of waiting for all targets.
            call.cancel()
        }
    }

    internal fun validResponse(format: Format, text: String): Boolean = when (format) {
        Format.TRACE -> validTrace(text)
        Format.DNS -> validDns(text)
    }

    private fun validTrace(text: String): Boolean {
        if (DesktopInternetVerifier.parseTrace(text) == null) return false
        val fields = text.lineSequence().filter { '=' in it }
            .associate { it.substringBefore('=') to it.substringAfter('=').trim() }
        val timestamp = fields["ts"]?.toDoubleOrNull() ?: return false
        return timestamp.isFinite() && timestamp > 0 && fields["colo"]?.matches(Regex("[A-Z]{3}")) == true
    }

    private fun validDns(text: String): Boolean = try {
        val input = JSONTokener(text)
        val json = JSONObject(input)
        val answers = json.optJSONArray("Answer")
        val questions = json.optJSONArray("Question")
        val question = questions?.optJSONObject(0)
        val validQuestion = questions?.length() == 1 &&
            question != null &&
            question.opt("type") == 1 &&
            question.optString("name").equals("example.com.", ignoreCase = true)
        val validStatus = json.opt("Status") == 0
        val validAnswer = answers?.let {
            (0 until it.length()).any { index -> validDnsAnswer(it.optJSONObject(index)) }
        } ?: false
        input.nextClean() == '\u0000' && validStatus && json.opt("TC") == false && validQuestion && validAnswer
    } catch (_: org.json.JSONException) {
        false
    }

    private fun validDnsAnswer(answer: JSONObject?): Boolean {
        if (answer == null || answer.opt("type") != 1) return false
        val name = answer.optString("name")
        val address = answer.optString("data")
        return name.equals("example.com.", ignoreCase = true) &&
            numericAddress(address) != null &&
            DesktopInternetVerifier.isGlobalAddress(address)
    }

    private fun numericAddress(host: String): InetAddress? {
        val parts = host.split('.')
        if (parts.size != 4) return null
        if (parts.any { it.isEmpty() || it.length > 3 || it.any { char -> char !in '0'..'9' } }) return null
        val octets = parts.map { it.toIntOrNull()?.takeIf { value -> value in 0..255 } ?: return null }
        return InetAddress.getByAddress(octets.map(Int::toByte).toByteArray())
    }

    private const val TIMEOUT_SECONDS = 4L
    private const val MAX_BYTES = 8_192
}
