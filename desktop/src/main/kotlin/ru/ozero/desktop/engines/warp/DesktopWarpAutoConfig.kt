package ru.ozero.desktop.engines.warp

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import ru.ozero.desktop.vpn.routing.RouteInputs
import ru.ozero.desktop.vpn.routing.RoutePlan
import ru.ozero.enginewarp.WarpConfig
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.Base64
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.resume

internal data class RegisteredDesktopWarpConfig(
    val profile: DesktopWarpProfile,
    val rawIni: String,
)

internal fun interface DesktopWarpRegistrationTransport {
    suspend fun postJson(url: String, body: String, userAgent: String): Result<String>
}

/** Android-compatible WARP mirror registration with bounded requests and peer validation. */
internal class DesktopWarpAutoConfig(
    private val transport: DesktopWarpRegistrationTransport = UrlConnectionWarpRegistrationTransport(),
    private val mirrors: List<String> = DEFAULT_MIRRORS,
    private val concurrency: Int = DEFAULT_CONCURRENCY,
    private val totalBudgetMs: Long = DEFAULT_TOTAL_BUDGET_MS,
    private val perMirrorTimeoutMs: Long = PER_MIRROR_TIMEOUT_MS,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private val lastSuccessMs = AtomicLong(0L)

    init {
        require(mirrors.size <= MAX_MIRRORS) { "Too many WARP registration mirrors" }
        require(concurrency in 1..MAX_CONCURRENCY) { "Invalid WARP mirror concurrency" }
        require(totalBudgetMs in 1..MAX_TOTAL_BUDGET_MS) { "Invalid WARP registration budget" }
        require(perMirrorTimeoutMs in 1..MAX_PER_MIRROR_TIMEOUT_MS) { "Invalid WARP mirror timeout" }
        require(mirrors.all(::isSecureMirrorUrl)) { "WARP registration mirrors must use HTTPS" }
    }

    fun remainingCooldownMs(): Long {
        val lastSuccess = lastSuccessMs.get()
        if (lastSuccess == 0L) return 0L
        val elapsed = (nowMs() - lastSuccess).coerceAtLeast(0L)
        return (COOLDOWN_MS - elapsed).coerceAtLeast(0L)
    }

    suspend fun register(onProgress: ((String) -> Unit)? = null): Result<RegisteredDesktopWarpConfig> {
        val cooldown = remainingCooldownMs()
        if (cooldown > 0L) return Result.failure(IOException("WARP registration cooldown is active"))
        if (mirrors.isEmpty()) return Result.failure(IOException("No WARP registration mirrors are configured"))

        val winner = withTimeoutOrNull(totalBudgetMs) { raceMirrors(mirrors, onProgress) }
            ?: return Result.failure(IOException("WARP registration exceeded its total time budget"))
        return winner.onSuccess { lastSuccessMs.set(nowMs()) }
    }

    private suspend fun raceMirrors(
        ordered: List<String>,
        onProgress: ((String) -> Unit)?,
    ): Result<RegisteredDesktopWarpConfig> = coroutineScope {
        val nextIndex = AtomicLong(0L)
        val inFlight = ArrayDeque<Deferred<Result<RegisteredDesktopWarpConfig>>>()
        var completed = 0
        var lastError: Throwable? = null

        repeat(minOf(concurrency, ordered.size)) {
            inFlight.add(spawnMirror(ordered[nextIndex.getAndIncrement().toInt()]))
        }
        while (inFlight.isNotEmpty()) {
            val finished = select<Deferred<Result<RegisteredDesktopWarpConfig>>> {
                inFlight.forEach { deferred -> deferred.onAwait { deferred } }
            }
            inFlight.remove(finished)
            val result = finished.await()
            completed++
            onProgress?.invoke("$completed/${ordered.size}")
            if (result.isSuccess) {
                inFlight.forEach { it.cancel() }
                return@coroutineScope result
            }
            lastError = result.exceptionOrNull() ?: lastError
            if (nextIndex.get() < ordered.size) {
                inFlight.add(spawnMirror(ordered[nextIndex.getAndIncrement().toInt()]))
            }
        }
        Result.failure(lastError ?: IOException("All WARP registration mirrors failed"))
    }

    private fun CoroutineScope.spawnMirror(url: String): Deferred<Result<RegisteredDesktopWarpConfig>> = async {
        try {
            val response = withTimeoutOrNull(perMirrorTimeoutMs) {
                transport.postJson(url, requestBodyFor(url), USER_AGENT)
            } ?: return@async Result.failure(IOException("WARP mirror request timed out"))
            response.fold(
                onSuccess = { body -> parseResponse(body) },
                onFailure = { Result.failure(it) },
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Result.failure(failure)
        }
    }

    private fun parseResponse(body: String): Result<RegisteredDesktopWarpConfig> = try {
        val rawIni = extractIniFromBody(body)
            ?: throw IOException("WARP response did not contain a WireGuard interface")
        val parsed = when (val result = DesktopWarpProfile.parse(rawIni)) {
            is DesktopWarpProfileResult.Parsed -> result.profile
            DesktopWarpProfileResult.InvalidProfile -> throw IOException("WARP response contains an invalid profile")
            DesktopWarpProfileResult.TooLarge -> throw IOException("WARP response profile exceeds the size limit")
        }
        validateCloudflarePeer(parsed.config)
        validateFullTunnelRoutes(parsed.config)
        validateRuntimeSettings(parsed.config)
        Result.success(RegisteredDesktopWarpConfig(profile = parsed, rawIni = rawIni))
    } catch (failure: Exception) {
        Result.failure(failure)
    }

    private fun extractIniFromBody(body: String): String? {
        if (body.toByteArray(Charsets.UTF_8).size > MAX_RESPONSE_BYTES) return null
        val trimmed = body.trim()
        if (!trimmed.startsWith("{")) return findInterfaceBlock(body)
        val json = runCatching { JSONObject(trimmed) }.getOrNull() ?: return findInterfaceBlock(body)
        if (json.has("success") && !json.optBoolean("success", false)) return null
        val content = json.optJSONObject("content")
        if (content != null) {
            sequenceOf("amQuick", "wgQuick").forEach { key ->
                findInterfaceBlock(content.optString(key).takeIf(String::isNotBlank))?.let { return it }
            }
            content.optString("configBase64").takeIf(String::isNotBlank)?.let { encoded ->
                val decoded = runCatching {
                    String(Base64.getMimeDecoder().decode(encoded), Charsets.UTF_8)
                }.getOrNull()
                (findInterfaceBlock(decoded) ?: decoded?.takeIf { it.startsWith("[Interface]") })
                    ?.let { return it }
            }
        }
        sequenceOf("data", "config", "wireguard", "conf").forEach { key ->
            val value = json.opt(key) as? String ?: return@forEach
            findInterfaceBlock(value)?.let { return it }
        }
        sequenceOf("data", "configs", "config").forEach { key ->
            val nested = json.optJSONObject(key) ?: return@forEach
            val names = nested.names() ?: return@forEach
            for (index in 0 until names.length()) {
                findInterfaceBlock(nested.optString(names.optString(index)))?.let { return it }
            }
        }
        return null
    }

    private fun findInterfaceBlock(text: String?): String? {
        if (text.isNullOrBlank()) return null
        val index = text.indexOf("[Interface]")
        return if (index >= 0) text.substring(index) else null
    }

    private fun validateRuntimeSettings(config: WarpConfig) {
        if (!WIREGUARD_KEY.matches(config.privateKey)) {
            throw IOException("WARP mirror returned an invalid private key")
        }
        if (config.mtu !in RoutePlan.MIN_MTU..RoutePlan.MAX_MTU ||
            config.keepaliveSeconds !in 0..MAX_KEEPALIVE_SECONDS
        ) {
            throw IOException("WARP mirror returned invalid tunnel parameters")
        }
        val dnsServers = config.dnsServers.map { RouteInputs.ip(it).literal }.distinct()
        if (dnsServers.size !in 1..RoutePlan.MAX_DNS_SERVERS) {
            throw IOException("WARP mirror returned an unsupported number of DNS servers")
        }
    }

    private fun validateCloudflarePeer(config: WarpConfig) {
        if (config.peerPublicKey != CLOUDFLARE_WARP_PEER_PUBKEY) {
            throw IOException("WARP mirror returned an unexpected Cloudflare peer key")
        }
        val host = config.peerEndpoint.substringBeforeLast(":").trim().lowercase()
        if (host != CLOUDFLARE_WARP_PEER_HOST && !isCloudflareWarpIp(host)) {
            throw IOException("WARP mirror returned an unexpected peer endpoint")
        }
    }

    private fun validateFullTunnelRoutes(config: WarpConfig) {
        try {
            config.allowedIps.forEach { RouteInputs.network(it) }
        } catch (failure: IllegalArgumentException) {
            throw IOException("WARP mirror returned an invalid peer route", failure)
        }
        val hasFullTunnelV4 = config.interfaceAddressV4.isNotBlank() && "0.0.0.0/0" in config.allowedIps
        val hasFullTunnelV6 = config.interfaceAddressV6.isNotBlank() && "::/0" in config.allowedIps
        if (!hasFullTunnelV4 && !hasFullTunnelV6) {
            throw IOException("WARP mirror must include full-tunnel IPv4 or IPv6 routes")
        }
    }

    private fun isCloudflareWarpIp(host: String): Boolean {
        val parts = host.split('.')
        if (parts.size != 4) return false
        val octets = parts.map { part ->
            if (part.isEmpty() || part.any { !it.isDigit() }) return false
            part.toIntOrNull()?.takeIf { it in 0..255 } ?: return false
        }
        return (octets[0] == 162 && octets[1] == 159 && octets[2] in 192..195) ||
            (octets[0] == 188 && octets[1] == 114 && octets[2] in 96..99)
    }

    companion object {
        const val CLOUDFLARE_WARP_PEER_PUBKEY = "bmXOC+F1FxEMF9dyiK2H5/1SUtzH0JuVo51h2wPfgyo="
        const val CLOUDFLARE_WARP_PEER_HOST = "engage.cloudflareclient.com"
        const val COOLDOWN_MS = 5 * 60 * 1000L
        const val DEFAULT_CONCURRENCY = 8
        const val DEFAULT_TOTAL_BUDGET_MS = 90_000L
        const val PER_MIRROR_TIMEOUT_MS = 12_000L
        const val MAX_RESPONSE_BYTES = 512 * 1024
        private val WIREGUARD_KEY = Regex("[A-Za-z0-9+/]{43}=")
        private const val MAX_KEEPALIVE_SECONDS = 65_535
        private const val MAX_MIRRORS = 128
        private const val MAX_CONCURRENCY = 16
        private const val MAX_TOTAL_BUDGET_MS = 120_000L
        private const val MAX_PER_MIRROR_TIMEOUT_MS = 30_000L
        private const val USER_AGENT = "okhttp/3.12.1"
        private const val REQUEST_BODY =
            "{\"selectedServices\":[],\"siteMode\":\"all\",\"deviceType\":\"computer\",\"endpoint\":\"162.159.195.1:500\"}"
        private const val GENERATOR_REQUEST_BODY =
            "{\"selectedServices\":[],\"siteMode\":\"all\",\"deviceType\":\"awg15\",\"endpoint\":\"162.159.195.1:500\",\"configFormat\":\"wireguard\",\"ipv6\":true}"
        val DEFAULT_MIRRORS = listOf(
            "https://warp-gen.cyb-portal.org/api/warp",
            "https://portawg11.netlify.app/api/warp",
            "https://warp-vless1.netlify.app/api/warp",
            "https://strugov.netlify.app/api/warp",
            "https://portawg1.netlify.app/api/warp",
            "https://portalwg.netlify.app/api/warp",
            "https://shadowportal.netlify.app/api/warp",
            "https://portal-flux.netlify.app/api/warp",
            "https://ghostportal.netlify.app/api/warp",
            "https://portal-void.netlify.app/api/warp",
            "https://portal-matrix.netlify.app/api/warp",
            "https://neonportal.netlify.app/api/warp",
            "https://bypass-portal.netlify.app/api/warp",
            "https://portal-nexus.netlify.app/api/warp",
            "https://cyberportal-core.netlify.app/api/warp",
            "https://dapper-brioche-3cb6bb.netlify.app/api/warp",
            "https://portal-infinity.netlify.app/api/warp",
            "https://portal-reactor.netlify.app/api/warp",
            "https://warp.cyberportal.workers.dev/api/warp",
            "https://kiber.cyberportal.workers.dev/api/warp",
            "https://vless.cyberportal.workers.dev/api/warp",
            "https://super.cyberportal.workers.dev/api/warp",
            "https://zet.cyberportal.workers.dev/api/warp",
            "https://vip-portal.cyberportal.workers.dev/api/warp",
            "https://xxx.cyberportal.workers.dev/api/warp",
            "https://test.cyberportal.workers.dev/api/warp",
            "https://zero.cyberportal.workers.dev/api/warp",
            "https://pro.cyberportal.workers.dev/api/warp",
            "https://vip-port.cyberportal.workers.dev/api/warp",
            "https://github.cyberportal.workers.dev/api/warp",
            "https://vip.cyberportal.workers.dev/api/warp",
            "https://portal.cyberportal.workers.dev/api/warp",
            "https://str.cyberportal.workers.dev/api/warp",
            "https://warp-vless.cyberportal.workers.dev/api/warp",
            "https://git.cyberportal.workers.dev/api/warp",
            "https://vless-portal.netlify.app/api/warp",
            "https://portal-warp.netlify.app/api/warp",
            "https://warp-vless.netlify.app/api/warp",
            "https://portal-vless.netlify.app/api/warp",
            "https://warp-porta.netlify.app/api/warp",
            "https://warpgen.netlify.app/api/warp",
            "https://warp.llimonix.workers.dev/api/generate",
        )

        fun requestBodyFor(url: String): String =
            if (url.endsWith("/api/generate")) GENERATOR_REQUEST_BODY else REQUEST_BODY

        private fun isSecureMirrorUrl(raw: String): Boolean = runCatching {
            val uri = URI(raw)
            uri.scheme.equals("https", ignoreCase = true) &&
                !uri.host.isNullOrBlank() &&
                uri.userInfo == null &&
                uri.fragment == null &&
                uri.rawQuery == null &&
                uri.port in setOf(-1, 443) &&
                uri.rawPath in setOf("/api/warp", "/api/generate")
        }.getOrDefault(false)
    }
}

internal class UrlConnectionWarpRegistrationTransport(
    private val openConnection: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
) : DesktopWarpRegistrationTransport {
    override suspend fun postJson(url: String, body: String, userAgent: String): Result<String> =
        suspendCancellableCoroutine { continuation ->
            val active = AtomicReference<HttpURLConnection?>()
            val context = continuation.context
            continuation.invokeOnCancellation {
                active.getAndSet(null)?.let { connection ->
                    Dispatchers.IO.dispatch(context) { runCatching { connection.disconnect() } }
                }
            }
            Dispatchers.IO.dispatch(context) {
                continuation.resume(runCatching { postJsonBlocking(url, body, userAgent, context, active) })
            }
        }

    private fun postJsonBlocking(
        url: String,
        body: String,
        userAgent: String,
        context: CoroutineContext,
        active: AtomicReference<HttpURLConnection?>,
    ): String {
        var target = URI(url)
        require(target.scheme.equals("https", ignoreCase = true) && !target.host.isNullOrBlank()) {
            "WARP registration requires an HTTPS mirror"
        }
        try {
            for (redirectCount in 0..MAX_REDIRECTS) {
                context.ensureActive()
                val connection = openConnection(URL(target.toASCIIString()))
                active.set(connection)
                context.ensureActive()
                configurePost(connection, userAgent)
                context.ensureActive()
                connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                val code = connection.responseCode
                if (code in REDIRECT_CODES) {
                    target = redirectTarget(target, connection, redirectCount)
                    active.getAndSet(null)?.disconnect()
                    continue
                }
                if (code !in 200..299) throw IOException("WARP mirror returned HTTP $code")
                return readBoundedResponse(connection, context)
            }
            throw IOException("WARP mirror redirect did not produce a response")
        } finally {
            active.getAndSet(null)?.disconnect()
        }
    }

    private fun configurePost(connection: HttpURLConnection, userAgent: String) {
        connection.requestMethod = "POST"
        connection.connectTimeout = DEFAULT_TIMEOUT_MS
        connection.readTimeout = DEFAULT_TIMEOUT_MS
        connection.instanceFollowRedirects = false
        connection.doOutput = true
        connection.setRequestProperty("Content-Type", "application/json")
        connection.setRequestProperty("Accept", "application/json")
        connection.setRequestProperty("User-Agent", userAgent)
    }

    private fun redirectTarget(current: URI, connection: HttpURLConnection, redirectCount: Int): URI {
        if (redirectCount == MAX_REDIRECTS) throw IOException("WARP mirror redirected too many times")
        val location = connection.getHeaderField("Location")
            ?: throw IOException("WARP mirror redirect did not include a target")
        return requireSecureRedirect(current.resolve(location))
    }

    private fun requireSecureRedirect(target: URI): URI {
        val secure = target.scheme.equals("https", ignoreCase = true) && !target.host.isNullOrBlank()
        if (!secure || target.userInfo != null || target.fragment != null) {
            throw IOException("WARP mirror redirected to an insecure or invalid target")
        }
        return target
    }

    private fun readBoundedResponse(connection: HttpURLConnection, context: CoroutineContext): String {
        if (connection.getHeaderFieldLong("Content-Length", -1L) > DesktopWarpAutoConfig.MAX_RESPONSE_BYTES) {
            throw IOException("WARP mirror response exceeds the size limit")
        }
        return connection.inputStream.use { input ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            var total = 0
            while (true) {
                context.ensureActive()
                val count = input.read(buffer)
                if (count < 0) break
                total += count
                if (total > DesktopWarpAutoConfig.MAX_RESPONSE_BYTES) {
                    throw IOException("WARP mirror response exceeds the size limit")
                }
                output.write(buffer, 0, count)
            }
            output.toString(Charsets.UTF_8.name())
        }
    }

    private companion object {
        const val DEFAULT_TIMEOUT_MS = 12_000
        const val MAX_REDIRECTS = 3
        val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
    }
}
