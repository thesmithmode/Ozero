package ru.ozero.desktop.settings

import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.X509TrustManager
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.HttpUrl.Companion.toHttpUrl
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.singboxfmt.AbstractBean
import ru.ozero.singboxfmt.ManualProfileBean
import ru.ozero.singboxfmt.SubscriptionDownloadRoute
import ru.ozero.singboxfmt.SubscriptionRoutePolicy
import ru.ozero.singboxfmt.VLESSBean
import ru.ozero.singboxfmt.collectSubscriptionCandidates
import ru.ozero.singboxfmt.isSubscriptionConfirmationAccepted
import ru.ozero.singboxfmt.isSubscriptionExpired
import ru.ozero.singboxfmt.requiresSubscriptionConfirmation
import ru.ozero.singboxconfig.ConfigBuilder
import ru.ozero.singboxsubscription.parser.parseSubscriptionBody
import ru.ozero.singboxsubscription.parser.SubscriptionInfoParser

class DesktopSubscriptionRefreshException(
    val errorCode: String,
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

internal const val DESKTOP_SUBSCRIPTION_SOCKS_PORT = 10818
internal const val SUBSCRIPTION_ERROR_BODY_TOO_LARGE = "body_too_large"

/** Refreshes a sing-box subscription using the same parser and outbound validation as Android. */
class DesktopSubscriptionClient(
    secureClient: OkHttpClient = buildSecureClient(),
    insecureClient: OkHttpClient = buildInsecureClient(),
    private val routePolicy: (DesktopSubscriptionGroup) -> SubscriptionRoutePolicy = {
        SubscriptionRoutePolicy.DIRECT_ONLY
    },
    private val proxySession: () -> DesktopSubscriptionSession? = { null },
) {
    private val secureClient = secureClient.forSubscription()
    private val insecureClient = insecureClient.forSubscription()

    private fun OkHttpClient.forSubscription() = newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .build()

    fun refresh(group: DesktopSubscriptionGroup, now: Long = System.currentTimeMillis()): DesktopSubscriptionGroup =
        fetchCandidatePool(group, now, retainCached = false).capSubscriptionProfiles(emptySet())

    /** Only the caller about to commit the catalogue may consume the temporary bounded extra candidates. */
    internal suspend fun refreshCandidatePool(group: DesktopSubscriptionGroup, now: Long): DesktopSubscriptionGroup =
        suspendCancellableCoroutine { continuation ->
            // The caller runs on IO. Cancellation must close the socket even during a blocking body read.
            val active = AtomicReference<Call?>()
            continuation.invokeOnCancellation { active.get()?.cancel() }
            continuation.resumeWith(
                runCatching {
                    fetchCandidatePool(group, now, retainCached = true) { call ->
                        active.set(call)
                        if (!continuation.isActive) call.cancel()
                    }
                },
            )
        }

    private fun fetchCandidatePool(
        group: DesktopSubscriptionGroup,
        now: Long,
        retainCached: Boolean,
        onCall: (Call) -> Unit = {},
    ): DesktopSubscriptionGroup {
        requireSupportedUrl(group.url)
        val route = downloadRoute(group)
        var (responseBody, userInfo) = fetch(group, now, route, onCall)
        val expiry = SubscriptionInfoParser.parseQuota(userInfo)?.expiryTimestamp ?: 0L
        var pool = if (isSubscriptionExpired(expiry, now)) {
            CandidatePool(emptyList(), false)
        } else {
            convertProfiles(group, parseBeans(responseBody), retainCached)
        }
        val needsConfirmation = requiresSubscriptionConfirmation(
            group.profiles.map { it.id },
            pool.profiles.map { it.id },
            pool.truncated,
            isSubscriptionExpired(expiry, now),
        )
        if (needsConfirmation) {
            val firstIds = pool.profiles.map { it.id }
            val confirmation = fetch(group, now, route, onCall, noCache = true)
            responseBody = confirmation.first
            userInfo = confirmation.second
            val confirmedExpiry = SubscriptionInfoParser.parseQuota(userInfo)?.expiryTimestamp ?: 0L
            pool = if (isSubscriptionExpired(confirmedExpiry, now)) {
                CandidatePool(emptyList(), false)
            } else {
                convertProfiles(group, parseBeans(responseBody), retainCached)
            }
            if (!isSubscriptionConfirmationAccepted(
                    firstIds,
                    pool.profiles.map { it.id },
                    pool.truncated,
                    isSubscriptionExpired(confirmedExpiry, now),
                )
            ) {
                throw DesktopSubscriptionRefreshException(ERROR_UNKNOWN, "Subscription confirmation did not match.")
            }
        }
        val info = SubscriptionInfoParser.parseQuota(userInfo)
        val usedBytes = info?.let {
            runCatching { Math.addExact(it.uploadBytes, it.downloadBytes) }.getOrDefault(Long.MAX_VALUE)
        }
        return group.copy(
            lastUpdated = now,
            lastAttemptAt = now,
            lastRefreshErrorCode = null,
            serverCount = pool.serverCount,
            bytesUsed = usedBytes ?: group.bytesUsed,
            bytesRemaining = info?.let { maxOf(0L, it.totalBytes - minOf(it.totalBytes, usedBytes ?: 0L)) }
                ?: group.bytesRemaining,
            expiryDate = info?.expiryTimestamp ?: group.expiryDate,
            profiles = pool.profiles,
        )
    }

    private fun downloadRoute(group: DesktopSubscriptionGroup): SubscriptionDownloadRoute<OkHttpClient> {
        fun policy() = if (group.updateWhenConnectedOnly) SubscriptionRoutePolicy.PROXY_ONLY else routePolicy(group)
        val session = if (group.allowInsecureTls || policy() == SubscriptionRoutePolicy.DIRECT_ONLY) {
            null
        } else {
            proxySession()
        }
        return SubscriptionDownloadRoute(
            direct = secureClient,
            policy = ::policy,
            verifiedTls = !group.allowInsecureTls,
            activeProxy = { client -> session?.bind(client) },
            responseFailure = { it is DesktopSubscriptionRefreshException },
        )
    }

    /** Downloads the bounded subscription body and its Subscription-Userinfo header. */
    private fun fetch(
        group: DesktopSubscriptionGroup,
        now: Long,
        route: SubscriptionDownloadRoute<OkHttpClient>,
        onCall: (Call) -> Unit,
        noCache: Boolean = false,
    ): Pair<String, String?> {
        var responseReceived = false
        var active: Call? = null
        fun download(client: OkHttpClient) = fetchFollowingRedirects(
            group, now, client, {
                active = it
                onCall(it)
            }, noCache,
        ) { responseReceived = true }
        try {
            val client = route.initial()
            return try {
                download(client)
            } catch (failure: IOException) {
                if (active?.isCanceled() == true) throw failure
                download(route.retry(failure))
            }
        } catch (failure: DesktopSubscriptionRefreshException) {
            throw failure
        } catch (failure: Exception) {
            throw DownloadFailure.from(failure, responseReceived)
        }
    }

    private fun fetchFollowingRedirects(
        group: DesktopSubscriptionGroup,
        now: Long,
        routeClient: OkHttpClient,
        onCall: (Call) -> Unit,
        noCache: Boolean,
        onResponse: () -> Unit,
    ): Pair<String, String?> {
        var request = Request.Builder()
            .url(group.url.trim())
            .header("User-Agent", USER_AGENT)
            .header("Accept", "text/plain, application/json, application/yaml, text/yaml, */*")
            .apply { if (noCache) header("Cache-Control", "no-cache") }
            .build()
        val allowInitialInsecure = group.allowInsecureTls && request.url.isHttps
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(CALL_TIMEOUT_SECONDS)
        var redirects = 0
        while (true) {
            val client = if (redirects == 0 && allowInitialInsecure) insecureClient else routeClient
            val call = client.newCall(request)
            onCall(call)
            call.timeout().deadlineNanoTime(deadline)
            call.execute().use { response ->
                onResponse()
                val next = redirectRequest(request, response, redirects)
                if (next == null) return readSubscriptionResponse(response, now)
                redirects++
                request = next
            }
        }
    }

    private fun readSubscriptionResponse(response: Response, now: Long): Pair<String, String?> {
        val userInfo = response.header("Subscription-Userinfo")
        val expiry = SubscriptionInfoParser.parseQuota(userInfo)?.expiryTimestamp ?: 0L
        val body = if (response.isSuccessful && isSubscriptionExpired(expiry, now)) {
            ""
        } else {
            readBoundedBody(response)
        }
        return body to userInfo
    }

    private fun redirectRequest(request: Request, response: Response, redirects: Int): Request? {
        if (response.code !in REDIRECT_CODES) return null
        val location = response.header("Location") ?: return null
        if (redirects >= MAX_REDIRECTS) rejectRedirect()
        val next = request.url.resolve(location) ?: rejectRedirect()
        if (request.url.isHttps && !next.isHttps) rejectRedirect()
        return request.newBuilder().url(next).build()
    }

    private fun rejectRedirect(): Nothing =
        throw DesktopSubscriptionRefreshException(ERROR_HTTP, "Subscription redirect was rejected.")

    private fun readBoundedBody(response: Response): String {
        if (!response.isSuccessful) {
            throw DesktopSubscriptionRefreshException(
                ERROR_HTTP,
                "Subscription server returned HTTP ${response.code}.",
            )
        }
        val body = response.body ?: return ""
        val bytes = if (body.contentLength() > MAX_BODY_BYTES) {
            null
        } else {
            body.byteStream().use { input -> input.readNBytes(MAX_BODY_BYTES + 1) }
        }
        if (bytes == null || bytes.size > MAX_BODY_BYTES) {
            throw DesktopSubscriptionRefreshException(
                SUBSCRIPTION_ERROR_BODY_TOO_LARGE,
                "Subscription response is too large.",
            )
        }
        return bytes.toString(body.contentType()?.charset(Charsets.UTF_8) ?: Charsets.UTF_8)
    }

    internal fun importBundled(group: DesktopSubscriptionGroup, body: String): DesktopSubscriptionGroup {
        val pool = try {
            convertProfiles(group, parseBeans(body), retainCached = false)
        } catch (_: DesktopSubscriptionRefreshException) {
            return group
        }
        return group.copy(profiles = pool.profiles, serverCount = pool.serverCount).capSubscriptionProfiles(emptySet())
    }

    private fun parseBeans(responseBody: String): List<AbstractBean> {
        var rejectedModern = 0
        val beans = try {
            parseSubscriptionBody(responseBody) { rejectedModern++ }
                .filterNot { it is ManualProfileBean }
        } catch (failure: Exception) {
            throw DesktopSubscriptionRefreshException(
                ERROR_NO_PROFILES,
                "Subscription response could not be parsed.",
                failure,
            )
        }
        if (rejectedModern > 0) {
            runCatching {
                DesktopLogStore().append(
                    DesktopLogStore.Level.WARN,
                    "sing-box",
                    "Subscription rejected unsupported modern profiles: $rejectedModern",
                )
            }
        }
        if (beans.isEmpty()) {
            throw DesktopSubscriptionRefreshException(ERROR_NO_PROFILES, "Subscription contains no servers.")
        }
        return beans
    }

    private data class CandidatePool(val profiles: List<DesktopSubscriptionProfile>, val truncated: Boolean) {
        // A truncated source gives a lower bound, not a total.
        val serverCount: Int
            get() = if (truncated) maxOf(MAX_PROFILES_PER_GROUP + 1, profiles.size) else profiles.size
    }

    private fun convertProfiles(
        group: DesktopSubscriptionGroup,
        beans: List<AbstractBean>,
        retainCached: Boolean,
    ): CandidatePool {
        val pool = try {
            collectCandidatePool(group, beans, retainCached)
        } catch (failure: DesktopSubscriptionRefreshException) {
            throw failure
        } catch (failure: Exception) {
            throw DesktopSubscriptionRefreshException(
                ERROR_NO_PROFILES,
                "Subscription response could not be converted to a supported profile.",
                failure,
            )
        }
        if (pool.profiles.isEmpty()) {
            throw DesktopSubscriptionRefreshException(
                ERROR_NO_PROFILES,
                "Subscription contains no supported desktop servers.",
            )
        }
        return pool
    }

    private fun collectCandidatePool(
        group: DesktopSubscriptionGroup,
        beans: List<AbstractBean>,
        retainCached: Boolean,
    ): CandidatePool {
        val cached = if (retainCached) group.profiles.mapTo(mutableSetOf()) { it.id } else emptySet()
        val pool = collectSubscriptionCandidates(beans, MAX_PROFILES_PER_GROUP, cached) { bean ->
            val profile = if (bean is VLESSBean && bean.type in setOf("xhttp", "splithttp")) {
                try {
                    DesktopSubscriptionProfile.importedXhttp(group.id, profileName(bean), bean)
                } catch (_: IllegalArgumentException) {
                    null
                }
            } else {
                val canonical = ConfigBuilder.supportedCanonicalBean(bean) ?: return@collectSubscriptionCandidates null
                toProfileOrNull(group, bean, canonical)
            } ?: return@collectSubscriptionCandidates null
            profile.id to profile
        }
        return CandidatePool(pool.candidates, pool.truncated)
    }

    private fun toProfileOrNull(
        group: DesktopSubscriptionGroup,
        bean: AbstractBean,
        canonical: ConfigBuilder.CanonicalBean,
    ): DesktopSubscriptionProfile? {
        val config = ConfigBuilder.buildProfileChainProxyConfigFromCanonical(
            selected = canonical,
            wrappers = emptyList(),
            socksPort = DESKTOP_SUBSCRIPTION_SOCKS_PORT,
            ipv6Enabled = false,
        )
        val profile = try {
            SingboxDesktopProfile.parse(config)
        } catch (_: IllegalArgumentException) {
            // A source can contain a mix of usable and invalid desktop endpoints.
            return null
        }
        return DesktopSubscriptionProfile(
            id = DesktopSubscriptionStore.profileId(group.id, config),
            name = profileName(bean),
            profileJson = profile.sourceJson,
        )
    }

    private fun profileName(bean: AbstractBean): String = bean.displayName()
        .filter { it >= ' ' && it.code != 0x7f }
        .take(MAX_PROFILE_NAME_LENGTH)
        .ifBlank { "${bean.serverAddress}:${bean.serverPort}" }

    private fun requireSupportedUrl(value: String) {
        val parsed = runCatching { value.trim().toHttpUrl() }.getOrNull()
        if (parsed == null || parsed.host.isBlank() || parsed.scheme !in setOf("http", "https")) {
            throw DesktopSubscriptionRefreshException(ERROR_INVALID_URL, "Subscription URL must use HTTP or HTTPS.")
        }
    }

    private object DownloadFailure {
        private const val ERROR_TLS_CERTIFICATE = "tls_certificate"
        private const val ERROR_TIMEOUT = "timeout"
        private const val ERROR_DNS = "dns"
        private const val ERROR_NETWORK = "network"

        fun from(failure: Exception, responseReceived: Boolean): DesktopSubscriptionRefreshException {
            val errorCode = classify(failure).let { code ->
                if (responseReceived && code == ERROR_UNKNOWN) ERROR_NO_PROFILES else code
            }
            return DesktopSubscriptionRefreshException(errorCode, messageFor(errorCode), failure)
        }

        private fun classify(error: Throwable): String {
            val causes = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Throwable, Boolean>())
            var current: Throwable? = error
            while (current != null && causes.add(current)) current = current.cause
            return when {
                causes.any { it is SSLPeerUnverifiedException } -> ERROR_TLS_CERTIFICATE
                causes.any { it is SSLException } && causes.any { it is CertificateException } -> ERROR_TLS_CERTIFICATE
                causes.any { it is SocketTimeoutException } -> ERROR_TIMEOUT
                causes.any { it is UnknownHostException } -> ERROR_DNS
                causes.any { it is IOException } -> ERROR_NETWORK
                else -> ERROR_UNKNOWN
            }
        }

        private fun messageFor(errorCode: String): String = when (errorCode) {
            ERROR_TLS_CERTIFICATE -> "Subscription certificate validation failed. Verify the source before retrying."
            ERROR_TIMEOUT -> "Subscription refresh timed out."
            ERROR_DNS -> "Subscription host could not be resolved."
            ERROR_NETWORK -> "Subscription could not be downloaded."
            ERROR_NO_PROFILES -> "Subscription response could not be read."
            else -> "Subscription refresh failed."
        }
    }

    internal companion object {
        private const val USER_AGENT = "OzeroVPN Desktop"
        private const val CALL_TIMEOUT_SECONDS = 60L
        private const val MAX_REDIRECTS = 20
        private val REDIRECT_CODES = setOf(300, 301, 302, 303, 307, 308)
        private const val MAX_BODY_BYTES = 8 * 1024 * 1024
        private const val MAX_PROFILES_PER_GROUP = 50
        private const val MAX_PROFILE_NAME_LENGTH = 256

        private const val ERROR_HTTP = "http"
        private const val ERROR_NO_PROFILES = "no_profiles"
        private const val ERROR_INVALID_URL = "invalid_url"
        private const val ERROR_UNKNOWN = "unknown"

        internal fun buildSecureClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .callTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()

        private fun buildInsecureClient(): OkHttpClient {
            val trustManager = object : X509TrustManager {
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
                override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String) = Unit
                override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String) = Unit
            }
            val context = SSLContext.getInstance("TLS").apply {
                init(null, arrayOf(trustManager), SecureRandom())
            }
            return OkHttpClient.Builder()
                .connectTimeout(20, TimeUnit.SECONDS)
                .readTimeout(45, TimeUnit.SECONDS)
                .callTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .sslSocketFactory(context.socketFactory, trustManager)
                .hostnameVerifier { _, _ -> true }
                .build()
        }
    }
}
