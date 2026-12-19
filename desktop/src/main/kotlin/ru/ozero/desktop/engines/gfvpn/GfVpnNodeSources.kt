package ru.ozero.desktop.engines.gfvpn

import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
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
}

/** Default HTTPS client: bounded body, short timeouts, no cookies, follows normal redirects. */
class GfVpnHttpClient(
    private val timeout: Duration = Duration.ofSeconds(DEFAULT_TIMEOUT_SECONDS),
    private val maxBytes: Int = MAX_BODY_BYTES,
) : GfVpnHttpGet {
    private val client: HttpClient = HttpClient.newBuilder()
        .connectTimeout(timeout)
        .followRedirects(HttpClient.Redirect.NORMAL)
        .build()

    override fun get(uri: URI, headers: Map<String, String>): String {
        val builder = HttpRequest.newBuilder(uri).timeout(timeout).GET().header("User-Agent", USER_AGENT)
        headers.forEach { (name, value) -> builder.header(name, value) }
        val response = try {
            client.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream())
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IOException("Запрос прерван", interrupted)
        }
        response.body().use { input ->
            val bytes = input.readNBytes(maxBytes + 1)
            if (response.statusCode() !in HTTP_OK..HTTP_LAST_SUCCESS) {
                throw IOException("Сервер ответил HTTP " + response.statusCode())
            }
            if (bytes.size > maxBytes) throw IOException("Ответ источника слишком большой")
            return String(bytes, Charsets.UTF_8)
        }
    }

    companion object {
        const val USER_AGENT: String = "v2rayNG/1.9 (Ozero gfVPN v2)"
        const val MAX_BODY_BYTES: Int = 2 * 1024 * 1024
        private const val DEFAULT_TIMEOUT_SECONDS = 15L
        private const val HTTP_OK = 200
        private const val HTTP_LAST_SUCCESS = 299
    }
}

/** Standard v2ray/Hiddify subscription: an http(s) URL returning a plain or base64 list of share links. */
class GfVpnSubscriptionSource(private val http: GfVpnHttpGet = GfVpnHttpClient()) {
    fun fetch(url: String): List<GfVpnNode> {
        val uri = GfVpnSources.requireHttpUri(url)
        val nodes = GfVpnShareLinks.parseAll(http.get(uri, emptyMap()))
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
    fun fetch(spec: GfVpnBackendSpec, country: String = ""): List<GfVpnNode> {
        require(spec.enabled) { "Источник get_config не настроен" }
        val primary = GfVpnSources.requireHttpUri(spec.url)
        val query = country.takeIf { it.matches(COUNTRY) }?.let { "country=" + it }
        val target = withQuery(primary, query)
        val headers = if (spec.apiKey.isEmpty()) {
            emptyMap()
        } else {
            mapOf("apikey" to spec.apiKey, "Authorization" to "Bearer " + spec.apiKey)
        }
        val body = try {
            http.get(target, headers)
        } catch (failure: IOException) {
            if (spec.front.isBlank()) throw failure
            val origin = URI(target.scheme, null, spec.front.trim(), target.port, null, null, null)
            val suffix = target.toString().removePrefix(target.scheme + "://" + target.rawAuthority)
            val mirror = origin.toString() + suffix
            http.get(GfVpnSources.requireHttpUri(mirror), headers)
        }
        return parseResponse(body, spec.publicKey)
    }

    internal fun parseResponse(body: String, publicKey: String): List<GfVpnNode> {
        val trimmed = body.trim()
        if (!trimmed.startsWith("{") && !trimmed.startsWith("[")) {
            requireSigned(publicKey.isEmpty(), "Ответ get_config не подписан")
            return GfVpnShareLinks.parseAll(trimmed)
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
        return entries.mapNotNull { (link, country) ->
            runCatching {
                val node = GfVpnShareLinks.parse(link)
                country?.let(GfVpnCountries::normalize)?.let { node.copy(countryCode = it) } ?: node
            }.getOrNull()
        }.distinctBy(GfVpnNode::key).take(GfVpnShareLinks.MAX_NODES)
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
    private val LOOPBACK_HOSTS = setOf("127.0.0.1", "localhost", "::1", "[::1]")

    /** Accepts https, or plain http only for loopback test/dev servers. */
    fun requireHttpUri(value: String): URI {
        val uri = runCatching { URI(value.trim()) }.getOrNull()
        val scheme = uri?.scheme?.lowercase(Locale.ROOT)
        val host = uri?.host?.lowercase(Locale.ROOT)
        require(uri != null && host != null && uri.userInfo == null) { "Некорректный адрес источника" }
        require(scheme == "https" || (scheme == "http" && host in LOOPBACK_HOSTS)) {
            "Адрес источника должен начинаться с https://"
        }
        return uri
    }
}
