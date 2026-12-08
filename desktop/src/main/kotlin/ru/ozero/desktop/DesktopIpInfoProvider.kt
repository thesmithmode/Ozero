package ru.ozero.desktop

import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

internal data class DesktopIpInfo(
    val ip: String,
    val country: String?,
    val countryCode: String?,
    val city: String?,
)

internal data class DesktopVerifiedConnection(
    val engineId: String,
    val info: DesktopIpInfo,
)

internal class DesktopIpInfoProvider(
    private val client: OkHttpClient = defaultClient(),
    private val endpoints: List<String> = DEFAULT_ENDPOINTS,
) {
    suspend fun fetch(): Result<DesktopIpInfo> = withContext(Dispatchers.IO) {
        var lastFailure: Throwable? = null
        for (endpoint in endpoints) {
            try {
                return@withContext Result.success(fetchFrom(endpoint))
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                lastFailure = failure
            }
        }
        Result.failure(lastFailure ?: IOException("No IP information endpoint succeeded"))
    }

    private fun fetchFrom(endpoint: String): DesktopIpInfo {
        val request = Request.Builder()
            .url(endpoint)
            .header("Accept", "application/json")
            .header("User-Agent", USER_AGENT)
            .get()
            .build()
        return client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("IP information endpoint returned HTTP ${response.code}")
            val body = response.body ?: throw IOException("IP information response is empty")
            val bytes = body.byteStream().readNBytes((MAX_RESPONSE_BYTES + 1).toInt())
            if (bytes.size.toLong() > MAX_RESPONSE_BYTES) throw IOException("IP information response is too large")
            parse(bytes.toString(Charsets.UTF_8))
        }
    }

    private fun parse(json: String): DesktopIpInfo {
        val value = try {
            JSONObject(json)
        } catch (_: Exception) {
            throw IOException("IP information response is invalid")
        }
        val ip = value.value("ip") ?: throw IOException("IP information response has no address")
        if (!isIpAddress(ip)) throw IOException("IP information response has an invalid address")
        return DesktopIpInfo(
            ip = ip,
            country = value.value("country_name") ?: value.value("country"),
            countryCode = value.value("country_code")
                ?.takeIf { it.length == 2 && it.all(Char::isLetter) }
                ?.uppercase(Locale.ROOT),
            city = value.value("city"),
        )
    }

    private fun JSONObject.value(key: String): String? = optString(key)
        .takeUnless { it.isBlank() || it == "null" }

    private fun isIpAddress(value: String): Boolean {
        if (value.contains(':')) {
            if (!value.matches(IPV6_CHARACTERS)) return false
            return runCatching { InetAddress.getByName(value).address.size == 16 }.getOrDefault(false)
        }
        val octets = value.split('.')
        return octets.size == 4 &&
            octets.all { octet ->
                octet.isNotEmpty() && octet.all(Char::isDigit) && octet.toIntOrNull()?.let { it in 0..255 } == true
            }
    }

    private companion object {
        val DEFAULT_ENDPOINTS = listOf("https://ipapi.co/json/", "https://ifconfig.co/json")
        val IPV6_CHARACTERS = Regex("[0-9A-Fa-f:.]+")
        const val USER_AGENT = "Ozero-Desktop-IpInfo/1"
        const val MAX_RESPONSE_BYTES = 16 * 1024L
        const val CONNECT_TIMEOUT_SECONDS = 5L
        const val READ_TIMEOUT_SECONDS = 5L
        const val CALL_TIMEOUT_SECONDS = 10L

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .callTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .proxy(Proxy.NO_PROXY)
            .build()
    }
}
