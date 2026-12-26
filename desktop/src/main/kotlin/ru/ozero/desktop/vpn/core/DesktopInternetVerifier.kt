package ru.ozero.desktop.vpn.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import ru.ozero.desktop.DesktopIpInfo
import ru.ozero.desktop.vpn.routing.DesktopRoutingPolicy
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.util.Locale
import java.util.concurrent.TimeUnit

internal class DesktopInternetVerifier(
    private val client: OkHttpClient = defaultClient(),
    private val endpoints: List<String> = DEFAULT_ENDPOINTS,
    private val timeoutMillis: Long = 20_000L,
    private val resultAddressAllowed: (String) -> Boolean = ::isGlobalAddress,
) {
    suspend fun verify(policy: DesktopRoutingPolicy, engineId: String): LinuxPolicyProbeResult {
        val allowed = endpoints.filter { policy.allowsProbe(it.toHttpUrl().host, engineId) }
        if (allowed.isEmpty()) {
            return LinuxPolicyProbeResult.Unavailable("Правила маршрутизации не позволяют проверить доступ в интернет.")
        }
        return withTimeoutOrNull(timeoutMillis) {
            firstProbeResponse(allowed) { endpoint ->
                try {
                    fetch(endpoint)
                } catch (_: IOException) {
                    null
                }
            }?.let { LinuxPolicyProbeResult.Verified(it) }
        } ?: LinuxPolicyProbeResult.Unavailable(UNAVAILABLE)
    }

    private suspend fun fetch(endpoint: String): DesktopIpInfo? = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(endpoint)
            .header("Accept", "application/json")
            .header("User-Agent", USER_AGENT)
            .get()
            .build()
        val call = client.newCall(request)
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            continuation.resumeWith(runCatching { call.execute().use { parseResponse(endpoint, it) } })
        }
    }

    private fun parseResponse(endpoint: String, response: Response): DesktopIpInfo? {
        if (response.code != HTTP_OK) return null
        val bytes = response.body?.byteStream()?.readNBytes(MAX_BYTES + 1) ?: return null
        if (bytes.size > MAX_BYTES) return null
        val text = bytes.toString(Charsets.UTF_8)
        return if (endpoint.endsWith(TRACE_PATH)) parseTrace(text, resultAddressAllowed) else parseJson(text)
    }

    private fun parseJson(text: String): DesktopIpInfo? {
        val value = runCatching { JSONObject(text) }.getOrNull() ?: return null
        val ip = value.optString("ip").takeIf(resultAddressAllowed) ?: return null
        return DesktopIpInfo(
            ip = ip,
            country = value.text("country_name") ?: value.text("country"),
            countryCode = countryCode(value.text("country_code")),
            city = value.text("city"),
        )
    }

    private fun JSONObject.text(key: String): String? = optString(key)
        .trim()
        .takeIf { it.isNotEmpty() && it != "null" && it.length <= MAX_TEXT && it.all { char -> !char.isISOControl() } }

    companion object {
        internal fun parseTrace(
            text: String,
            addressAllowed: (String) -> Boolean = ::isGlobalAddress,
        ): DesktopIpInfo? {
            val fields = text.lineSequence()
                .filter { '=' in it }
                .associate { it.substringBefore('=') to it.substringAfter('=').trim() }
            val ip = fields["ip"]?.takeIf(addressAllowed) ?: return null
            return DesktopIpInfo(ip = ip, country = null, countryCode = countryCode(fields["loc"]), city = null)
        }

        private fun countryCode(value: String?): String? = value
            ?.takeIf { it.length == 2 && it.all(Char::isLetter) }
            ?.uppercase(Locale.ROOT)

        val DEFAULT_ENDPOINTS = listOf(
            "https://ipapi.co/json/",
            "https://ifconfig.co/json",
            "https://www.cloudflare.com$TRACE_PATH",
            "https://api.ipify.org/?format=json",
        )
        private const val TRACE_PATH = "/cdn-cgi/trace"
        private const val UNAVAILABLE = "Не удалось подтвердить доступ в интернет через туннель."
        private const val USER_AGENT = "Ozero-Desktop-IpInfo/1"
        private const val HTTP_OK = 200
        private const val MAX_BYTES = 16 * 1024
        private const val MAX_TEXT = 64
        private const val CONNECT_TIMEOUT_SECONDS = 4L
        private const val CALL_TIMEOUT_SECONDS = 6L

        private fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .callTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .proxy(Proxy.NO_PROXY)
            .build()

        private val ADDRESS_LITERAL = Regex("[0-9A-Fa-f.:]+")

        internal fun isGlobalAddress(value: String): Boolean {
            if (!value.matches(ADDRESS_LITERAL)) return false
            if (!value.contains(':') && !isDottedQuad(value)) return false
            val address = runCatching { InetAddress.getByName(value) }.getOrNull() ?: return false
            return LOCAL_CHECKS.none { it(address) } && !isSharedOrUniqueLocal(address)
        }

        private val LOCAL_CHECKS: List<(InetAddress) -> Boolean> = listOf(
            InetAddress::isAnyLocalAddress,
            InetAddress::isLoopbackAddress,
            InetAddress::isLinkLocalAddress,
            InetAddress::isSiteLocalAddress,
            InetAddress::isMulticastAddress,
        )

        private fun isDottedQuad(value: String): Boolean {
            val parts = value.split('.')
            return parts.size == 4 && parts.all { part -> part.toIntOrNull()?.takeIf { it in 0..255 } != null }
        }

        private fun isSharedOrUniqueLocal(address: InetAddress): Boolean {
            val bytes = address.address
            val first = bytes[0].toInt() and 0xFF
            val second = bytes[1].toInt() and 0xFF
            return if (bytes.size == 4) {
                first == 100 && second in 64..127 || first == 198 && second in 18..19 || first == 0
            } else {
                first and 0xFE == 0xFC
            }
        }
    }
}
