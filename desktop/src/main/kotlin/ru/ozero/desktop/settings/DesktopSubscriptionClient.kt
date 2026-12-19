package ru.ozero.desktop.settings

import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.HttpUrl.Companion.toHttpUrl
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.singboxfmt.AbstractBean
import ru.ozero.singboxconfig.BeanSupportDecision
import ru.ozero.singboxconfig.ConfigBuilder
import ru.ozero.singboxsubscription.parser.Base64BundleParser
import ru.ozero.singboxsubscription.parser.RawShareLinksParser
import ru.ozero.singboxsubscription.parser.SubscriptionInfoParser

class DesktopSubscriptionRefreshException(
    val errorCode: String,
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

/** Refreshes a sing-box subscription using the same parser and outbound validation as Android. */
class DesktopSubscriptionClient(
    private val secureClient: OkHttpClient = buildSecureClient(),
    private val insecureClient: OkHttpClient = buildInsecureClient(),
) {
    fun refresh(group: DesktopSubscriptionGroup, now: Long = System.currentTimeMillis()): DesktopSubscriptionGroup {
        requireSupportedUrl(group.url)
        val (responseBody, userInfo) = fetch(group)
        val profiles = convertProfiles(group, parseBeans(responseBody))
        val info = SubscriptionInfoParser.parse(userInfo)
        val usedBytes = info?.let {
            runCatching { Math.addExact(it.uploadBytes, it.downloadBytes) }.getOrDefault(Long.MAX_VALUE)
        }
        return group.copy(
            lastUpdated = now,
            lastAttemptAt = now,
            lastRefreshErrorCode = null,
            serverCount = profiles.size,
            bytesUsed = usedBytes ?: group.bytesUsed,
            bytesRemaining = info?.let { maxOf(0L, it.totalBytes - minOf(it.totalBytes, usedBytes ?: 0L)) }
                ?: group.bytesRemaining,
            expiryDate = info?.expiryTimestamp ?: group.expiryDate,
            profiles = profiles,
        )
    }

    /** Downloads the bounded subscription body and its Subscription-Userinfo header. */
    private fun fetch(group: DesktopSubscriptionGroup): Pair<String, String?> {
        val request = Request.Builder()
            .url(group.url.trim())
            .header("User-Agent", USER_AGENT)
            .header("Accept", "text/plain, application/json, application/yaml, text/yaml, */*")
            .build()
        var responseReceived = false
        try {
            val client = if (group.allowInsecureTls) insecureClient else secureClient
            return client.newCall(request).execute().use { response ->
                responseReceived = true
                readBoundedBody(response) to response.header("Subscription-Userinfo")
            }
        } catch (failure: DesktopSubscriptionRefreshException) {
            throw failure
        } catch (failure: Exception) {
            val errorCode = classify(failure).let { code ->
                if (responseReceived && code == ERROR_UNKNOWN) ERROR_NO_PROFILES else code
            }
            val message = if (errorCode == ERROR_NO_PROFILES) {
                "Subscription response could not be read."
            } else {
                messageFor(errorCode)
            }
            throw DesktopSubscriptionRefreshException(errorCode, message, failure)
        }
    }

    private fun readBoundedBody(response: Response): String {
        if (!response.isSuccessful) {
            throw DesktopSubscriptionRefreshException(
                ERROR_HTTP,
                "Subscription server returned HTTP ${response.code}.",
            )
        }
        val body = response.body ?: throw DesktopSubscriptionRefreshException(
            ERROR_NO_PROFILES,
            "Subscription response is empty.",
        )
        val bytes = if (body.contentLength() > MAX_BODY_BYTES) {
            null
        } else {
            body.byteStream().use { input -> input.readNBytes(MAX_BODY_BYTES + 1) }
        }
        if (bytes == null || bytes.size > MAX_BODY_BYTES) {
            throw DesktopSubscriptionRefreshException(
                ERROR_BODY_TOO_LARGE,
                "Subscription response is too large.",
            )
        }
        return bytes.toString(body.contentType()?.charset(Charsets.UTF_8) ?: Charsets.UTF_8)
    }

    private fun parseBeans(responseBody: String): List<AbstractBean> {
        val beans = try {
            Base64BundleParser.parse(responseBody).ifEmpty { RawShareLinksParser.parse(responseBody) }
        } catch (failure: Exception) {
            throw DesktopSubscriptionRefreshException(
                ERROR_NO_PROFILES,
                "Subscription response could not be parsed.",
                failure,
            )
        }
        if (beans.isEmpty()) {
            throw DesktopSubscriptionRefreshException(ERROR_NO_PROFILES, "Subscription contains no servers.")
        }
        return beans
    }

    private fun convertProfiles(
        group: DesktopSubscriptionGroup,
        beans: List<AbstractBean>,
    ): List<DesktopSubscriptionProfile> {
        val profiles = try {
            beans.asSequence()
                .filter { ConfigBuilder.supportDecision(it) is BeanSupportDecision.Supported }
                .map { bean -> toProfile(group, bean) }
                .distinctBy(DesktopSubscriptionProfile::id)
                .take(MAX_PROFILES_PER_GROUP)
                .toList()
        } catch (failure: DesktopSubscriptionRefreshException) {
            throw failure
        } catch (failure: Exception) {
            throw DesktopSubscriptionRefreshException(
                ERROR_NO_PROFILES,
                "Subscription response could not be converted to a supported profile.",
                failure,
            )
        }
        if (profiles.isEmpty()) {
            throw DesktopSubscriptionRefreshException(
                ERROR_NO_PROFILES,
                "Subscription contains no supported desktop servers.",
            )
        }
        return profiles
    }

    private fun toProfile(group: DesktopSubscriptionGroup, bean: AbstractBean): DesktopSubscriptionProfile {
        val canonical = ConfigBuilder.canonicalBean(bean)
        val config = ConfigBuilder.buildProfileChainProxyConfigFromCanonical(
            selected = canonical,
            wrappers = emptyList(),
            socksPort = DESKTOP_SUBSCRIPTION_SOCKS_PORT,
            ipv6Enabled = false,
        )
        val profile = try {
            SingboxDesktopProfile.parse(config)
        } catch (_: IllegalArgumentException) {
            throw DesktopSubscriptionRefreshException(
                ERROR_NO_PROFILES,
                "A subscription server produced an unsupported desktop profile.",
            )
        }
        val name = bean.displayName()
            .filter { it >= ' ' && it.code != 0x7f }
            .take(MAX_PROFILE_NAME_LENGTH)
            .ifBlank { "${bean.serverAddress}:${bean.serverPort}" }
        return DesktopSubscriptionProfile(
            id = DesktopSubscriptionStore.profileId(group.id, config),
            name = name,
            profileJson = profile.sourceJson,
        )
    }

    private fun requireSupportedUrl(value: String) {
        val parsed = runCatching { value.trim().toHttpUrl() }.getOrNull()
        if (parsed == null || parsed.host.isBlank() || parsed.scheme !in setOf("http", "https")) {
            throw DesktopSubscriptionRefreshException(ERROR_INVALID_URL, "Subscription URL must use HTTP or HTTPS.")
        }
    }

    private fun classify(error: Throwable): String {
        val causes = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Throwable, Boolean>())
        var current: Throwable? = error
        while (current != null && causes.add(current)) current = current.cause
        return when {
            causes.any { it is javax.net.ssl.SSLException } -> ERROR_TLS_CERTIFICATE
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
        else -> "Subscription refresh failed."
    }

    private companion object {
        const val USER_AGENT = "OzeroVPN Desktop"
        const val MAX_BODY_BYTES = 8 * 1024 * 1024
        const val MAX_PROFILES_PER_GROUP = 50
        const val MAX_PROFILE_NAME_LENGTH = 256
        const val DESKTOP_SUBSCRIPTION_SOCKS_PORT = 10818

        const val ERROR_TLS_CERTIFICATE = "tls_certificate"
        const val ERROR_TIMEOUT = "timeout"
        const val ERROR_DNS = "dns"
        const val ERROR_HTTP = "http"
        const val ERROR_NO_PROFILES = "no_profiles"
        const val ERROR_BODY_TOO_LARGE = "body_too_large"
        const val ERROR_INVALID_URL = "invalid_url"
        const val ERROR_NETWORK = "network"
        const val ERROR_UNKNOWN = "unknown"

        fun buildSecureClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .callTimeout(60, TimeUnit.SECONDS)
            .build()

        fun buildInsecureClient(): OkHttpClient {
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
                .callTimeout(60, TimeUnit.SECONDS)
                .sslSocketFactory(context.socketFactory, trustManager)
                .hostnameVerifier { _, _ -> true }
                .build()
        }
    }
}
