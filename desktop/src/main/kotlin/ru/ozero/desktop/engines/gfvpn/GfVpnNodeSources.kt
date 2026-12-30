package ru.ozero.desktop.engines.gfvpn

import java.io.IOException
import java.net.URI
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.time.Duration
import java.util.Base64
import java.util.Locale
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** Minimal HTTP GET used by node sources; injectable for tests. */
fun interface GfVpnHttpGet {
    @Throws(IOException::class)
    fun get(uri: URI, headers: Map<String, String>): String

    fun get(uri: URI, headers: Map<String, String>, ipv6Enabled: Boolean): String = get(uri, headers)
}

/** Default HTTPS client: bounded body, short timeouts, no cookies, follows normal redirects. */
class GfVpnHttpClient(
    private val timeout: Duration = Duration.ofSeconds(DEFAULT_TIMEOUT_SECONDS),
    private val maxBytes: Int = MAX_BODY_BYTES,
) : GfVpnHttpGet {
    private val transport = GfVpnSecureHttp(timeout, maxBytes)

    override fun get(uri: URI, headers: Map<String, String>): String = get(uri, headers, true)

    override fun get(uri: URI, headers: Map<String, String>, ipv6Enabled: Boolean): String =
        transport.get(uri, headers, ipv6Enabled)

    companion object {
        const val USER_AGENT: String = "v2rayNG/1.9 (Ozero gfVPN v2)"
        const val MAX_BODY_BYTES: Int = 2 * 1024 * 1024
        private const val DEFAULT_TIMEOUT_SECONDS = 15L
    }
}

/** Standard v2ray/Hiddify subscription: an http(s) URL returning a plain or base64 list of share links. */
class GfVpnSubscriptionSource(private val http: GfVpnHttpGet = GfVpnHttpClient()) {
    fun fetch(url: String, ipv6Enabled: Boolean = true): List<GfVpnNode> = fetch(url, ipv6Enabled, false)

    internal fun fetchForStorage(url: String, ipv6Enabled: Boolean, noCache: Boolean = false): List<GfVpnNode> =
        fetch(url, ipv6Enabled, true, noCache)

    private fun fetch(
        url: String,
        ipv6Enabled: Boolean,
        forStorage: Boolean,
        noCache: Boolean = false,
    ): List<GfVpnNode> {
        val uri = GfVpnSources.requireHttpUri(url)
        val headers = if (noCache) mapOf("Cache-Control" to "no-cache") else emptyMap()
        val body = http.get(uri, headers, ipv6Enabled)
        val nodes = if (forStorage) {
            GfVpnShareLinks.parseForStorage(body) { node ->
                !GfVpnPublicSource.isPublicSubscriptionUrl(uri.toString()) || safePublicSourceNode(node)
            }
        } else if (GfVpnPublicSource.isPublicSubscriptionUrl(uri.toString())
        ) {
            GfVpnShareLinks.parseAdmitted(body, ::safePublicSourceNode)
        } else {
            GfVpnShareLinks.parseAll(body)
        }
        if (nodes.isEmpty()) throw IOException("Подписка не содержит поддерживаемых серверов")
        return nodes
    }
}

/**
 * Backend source in the gfVPN "url;front;pubkey" contract. [url] is the get_config endpoint,
 * [front] an optional mirror host tried when the primary host fails, [publicKey] an optional base64
 * Ed25519 key; when set, responses must be signed. [apiKey] (e.g. a Supabase anon key) is sent as
 * "apikey" and bearer authorization. The source is disabled while the URL is empty.
 */
data class GfVpnBackendSpec(
    val url: String,
    val front: String = "",
    val publicKey: String = "",
    val apiKey: String = "",
) {
    val enabled: Boolean get() = url.isNotBlank()

    override fun toString(): String = "GfVpnBackendSpec(url=<redacted>, front=<redacted>, " +
        "publicKey=<redacted>, apiKey=<redacted>)"

    fun encode(): String = listOf(url, front, publicKey).joinToString(";")

    companion object {
        fun parse(spec: String, apiKey: String = ""): GfVpnBackendSpec {
            val parts = spec.trim().split(';').map(String::trim)
            require(parts.size <= 3) { "Формат источника: url;front;pubkey" }
            return GfVpnBackendSpec(
                url = parts.first(),
                front = parts.getOrElse(1) { "" },
                publicKey = parts.getOrElse(2) { "" },
                apiKey = apiKey.trim(),
            )
        }
    }
}

class GfVpnBackendSource(private val http: GfVpnHttpGet = GfVpnHttpClient()) {
    fun fetch(spec: GfVpnBackendSpec, country: String = "", ipv6Enabled: Boolean = true): List<GfVpnNode> =
        fetch(spec, country, ipv6Enabled, false)

    internal fun fetchForStorage(
        spec: GfVpnBackendSpec,
        ipv6Enabled: Boolean,
        noCache: Boolean = false,
    ): List<GfVpnNode> = fetch(spec, "", ipv6Enabled, true, noCache)

    private fun fetch(
        spec: GfVpnBackendSpec,
        country: String,
        ipv6Enabled: Boolean,
        forStorage: Boolean,
        noCache: Boolean = false,
    ): List<GfVpnNode> {
        require(spec.enabled) { "Источник get_config не настроен" }
        val primary = GfVpnSources.requireHttpUri(spec.url)
        val query = country.takeIf { it.matches(COUNTRY) }?.let { "country=" + it }
        val target = withQuery(primary, query)
        val authHeaders = if (spec.apiKey.isEmpty()) {
            emptyMap()
        } else {
            mapOf("apikey" to spec.apiKey, "Authorization" to "Bearer " + spec.apiKey)
        }
        val headers = if (noCache) authHeaders + ("Cache-Control" to "no-cache") else authHeaders
        val body = try {
            http.get(target, headers, ipv6Enabled)
        } catch (failure: IOException) {
            if (Thread.currentThread().isInterrupted) throw failure
            if (spec.front.isBlank()) throw failure
            val origin = URI(target.scheme, null, spec.front.trim(), target.port, null, null, null)
            val suffix = target.toString().removePrefix(target.scheme + "://" + target.rawAuthority)
            val mirror = origin.toString() + suffix
            http.get(GfVpnSources.requireHttpUri(mirror), headers, ipv6Enabled)
        }
        return parseResponse(body, spec.publicKey, forStorage)
    }

    internal fun parseResponse(body: String, publicKey: String): List<GfVpnNode> = parseResponse(body, publicKey, false)

    private fun parseResponse(body: String, publicKey: String, forStorage: Boolean): List<GfVpnNode> {
        val trimmed = body.trim()
        if (!trimmed.startsWith("{") && !trimmed.startsWith("[")) {
            requireSigned(publicKey.isEmpty(), "Ответ get_config не подписан")
            return if (forStorage) GfVpnShareLinks.parseForStorage(trimmed) else GfVpnShareLinks.parseAll(trimmed)
        }
        val (entries, signature) = if (trimmed.startsWith("{")) {
            val json = parseObject(trimmed)
            entriesOf(nodesArray(json)) to json.optString("signature").takeIf(String::isNotEmpty)
        } else {
            entriesOf(parseArray(trimmed)) to null
        }
        if (publicKey.isNotEmpty()) {
            val signed = entries.joinToString("\n") { it.first }
            requireSigned(
                signature != null && verifyEd25519(publicKey, signed, signature),
                "Подпись ответа get_config не прошла проверку",
            )
        }
        val nodes = entries.mapNotNull { (link, country) ->
            val result = runCatching {
                val node = if (forStorage) GfVpnShareLinks.parseStorageLink(link) else GfVpnShareLinks.parse(link)
                country?.let(GfVpnCountries::normalize)?.let { node.copy(countryCode = it) } ?: node
            }
            if (forStorage && result.exceptionOrNull() is MalformedXhttpLink) result.getOrThrow()
            result.getOrNull()
        }
        return if (forStorage) {
            GfVpnXhttp.storageNodes(nodes)
        } else {
            nodes.distinctBy { it.key }.take(GfVpnShareLinks.MAX_NODES)
        }
    }

    private fun requireSigned(condition: Boolean, message: String) {
        if (!condition) throw IOException(message)
    }

    private fun nodesArray(json: JSONObject): JSONArray =
        json.opt("nodes") as? JSONArray ?: throw IOException("Ответ get_config без nodes")

    private fun parseArray(text: String): JSONArray = try {
        JSONArray(text)
    } catch (_: JSONException) {
        throw IOException("Некорректный ответ get_config")
    }

    private fun parseObject(text: String): JSONObject = try {
        JSONObject(text)
    } catch (_: JSONException) {
        throw IOException("Некорректный ответ get_config")
    }

    private fun entriesOf(array: JSONArray): List<Pair<String, String?>> {
        val indices = 0 until array.length()
        return indices.mapNotNull { index -> entryAt(array, index) }
    }

    private fun entryAt(array: JSONArray, index: Int): Pair<String, String?>? =
        when (val item = array.opt(index)) {
            is String -> item to null
            is JSONObject -> item.optString("link").takeIf(String::isNotEmpty)?.let { link ->
                link to item.optString("country").takeIf(String::isNotEmpty)
            }
            else -> null
        }

    private fun withQuery(uri: URI, extra: String?): URI {
        if (extra == null) return uri
        val query = listOfNotNull(uri.rawQuery, extra).joinToString("&")
        return URI(uri.scheme + "://" + uri.rawAuthority + uri.rawPath + "?" + query)
    }

    companion object {
        private val COUNTRY = Regex("[A-Z]{2}")
        private val ED25519_X509_PREFIX = byteArrayOf(
            0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00,
        )
        private const val ED25519_KEY_BYTES = 32

        /** Verifies a base64 Ed25519 signature over UTF-8 [message] with a raw base64 32-byte key. */
        fun verifyEd25519(publicKey: String, message: String, signature: String): Boolean = runCatching {
            val raw = Base64.getDecoder().decode(publicKey.trim())
            require(raw.size == ED25519_KEY_BYTES)
            val key = KeyFactory.getInstance("Ed25519").generatePublic(X509EncodedKeySpec(ED25519_X509_PREFIX + raw))
            Signature.getInstance("Ed25519").run {
                initVerify(key)
                update(message.toByteArray(Charsets.UTF_8))
                verify(Base64.getDecoder().decode(signature.trim()))
            }
        }.getOrDefault(false)
    }
}

internal object GfVpnSources {
    class HttpsRequired : IllegalArgumentException("Адрес источника должен начинаться с https://")
    private val LOOPBACK_HOSTS = setOf("127.0.0.1", "localhost", "::1", "[::1]")

    /** Accepts https, or plain http only for loopback test/dev servers. */
    fun requireHttpUri(value: String): URI {
        val uri = runCatching { URI(value.trim()) }.getOrNull()
        val scheme = uri?.scheme?.lowercase(Locale.ROOT)
        val host = uri?.host?.lowercase(Locale.ROOT)
        require(uri != null && host != null && uri.userInfo == null) { "Некорректный адрес источника" }
        if (scheme != "https" && !(scheme == "http" && host in LOOPBACK_HOSTS)) throw HttpsRequired()
        return uri
    }
}
