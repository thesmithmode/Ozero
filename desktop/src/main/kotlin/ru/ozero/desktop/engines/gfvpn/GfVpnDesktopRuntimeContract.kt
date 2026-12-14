package ru.ozero.desktop.engines.gfvpn

import java.net.URI
import java.util.Locale
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import ru.ozero.desktop.vpn.core.SocksCredentials

/**
 * Process contract a vendor-supplied desktop gfVPN runtime must implement (version 1).
 * See docs/desktop/gfvpn-runtime-contract.md. Ozero launches "<runtime> --ozero-stdio-contract=1",
 * writes one JSON request line to stdin and keeps stdin open; closing stdin requests shutdown.
 * The runtime prints one JSON event per stdout line; any other stdout line is ignored.
 */
object GfVpnDesktopRuntimeContract {
    const val VERSION: Int = 1
    const val CONTRACT_ARGUMENT: String = "--ozero-stdio-contract=1"
    const val MAX_LINE_LENGTH: Int = 16 * 1024
    const val MAX_UPSTREAM_HOSTS: Int = 128
    const val LOOPBACK: String = "127.0.0.1"

    private val HOST_PATTERN = Regex("[A-Za-z0-9._:-]{1,253}")
    private val COUNTRY_PATTERN = Regex("[A-Z]{2}")
    private val CLIENT_ID_PATTERN = Regex("[A-Za-z0-9-]{8,64}")
    private val LOOPBACK_HOSTS = setOf("127.0.0.1", "localhost")
    private const val MAX_MESSAGE_LENGTH = 512
    private const val MAX_CODE_LENGTH = 64

    fun requestLine(
        workDir: String,
        country: String,
        clientId: String,
        socksPort: Int,
        credentials: SocksCredentials,
        options: GfVpnDesktopOptions,
    ): String {
        require(workDir.isNotBlank()) { "gfVPN work directory is required" }
        require(COUNTRY_PATTERN.matches(country)) { "Invalid gfVPN country code" }
        require(CLIENT_ID_PATTERN.matches(clientId)) { "Invalid gfVPN client identifier" }
        require(socksPort in 1..65_535) { "Invalid gfVPN SOCKS port" }
        val effective = options.effective()
        return JSONObject()
            .put("version", VERSION)
            .put("workDir", workDir)
            .put("country", country)
            .put("clientId", clientId)
            .put(
                "socks",
                JSONObject()
                    .put("host", LOOPBACK)
                    .put("port", socksPort)
                    .put("username", credentials.username)
                    .put("password", credentials.password),
            )
            .put(
                "options",
                JSONObject()
                    .put("serverSelection", effective.serverSelection)
                    .put("transport", effective.transport)
                    .put("simultaneousConnections", effective.simultaneousConnections)
                    .put("maxConcurrentAttempts", effective.maxConcurrentAttempts)
                    .put("rotation", effective.rotation)
                    .put("autoUpdate", effective.autoUpdate)
                    .put("cachedNodes", effective.cachedNodes)
                    .put("bypassLocalServices", effective.bypassLocalServices),
            )
            .toString()
    }

    fun parseEvent(line: String): GfVpnDesktopRuntimeEvent {
        if (line.length > MAX_LINE_LENGTH) return GfVpnDesktopRuntimeEvent.Ignored
        val json = try {
            JSONObject(line.trim())
        } catch (_: JSONException) {
            return GfVpnDesktopRuntimeEvent.Ignored
        }
        return when (json.optString("event")) {
            "ready" -> parseReady(json)
            "captcha" -> {
                val url = json.optString("url")
                if (isLoopbackHttpUrl(url)) {
                    GfVpnDesktopRuntimeEvent.Captcha(url)
                } else {
                    GfVpnDesktopRuntimeEvent.Invalid("gfVPN runtime sent a non-loopback CAPTCHA address")
                }
            }
            "status" -> GfVpnDesktopRuntimeEvent.Status(json.optString("message").take(MAX_MESSAGE_LENGTH))
            "error" -> GfVpnDesktopRuntimeEvent.Failure(
                json.optString("code").take(MAX_CODE_LENGTH),
                json.optString("message").take(MAX_MESSAGE_LENGTH),
            )
            else -> GfVpnDesktopRuntimeEvent.Ignored
        }
    }

    fun isLoopbackHttpUrl(value: String): Boolean {
        val uri = try {
            URI(value)
        } catch (_: Exception) {
            return false
        }
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
        val host = uri.host?.lowercase(Locale.ROOT)
        return (scheme == "http" || scheme == "https") && host in LOOPBACK_HOSTS && uri.userInfo == null
    }

    private fun parseReady(json: JSONObject): GfVpnDesktopRuntimeEvent {
        val array = json.opt("upstreamHosts") as? JSONArray
            ?: return GfVpnDesktopRuntimeEvent.Invalid("gfVPN runtime did not report upstream hosts")
        if (array.length() !in 1..MAX_UPSTREAM_HOSTS) {
            return GfVpnDesktopRuntimeEvent.Invalid("gfVPN runtime reported an invalid number of upstream hosts")
        }
        val hosts = (0 until array.length()).map { index -> array.opt(index) }
        if (hosts.any { host -> host !is String || !HOST_PATTERN.matches(host) }) {
            return GfVpnDesktopRuntimeEvent.Invalid("gfVPN runtime reported an invalid upstream host")
        }
        return GfVpnDesktopRuntimeEvent.Ready(hosts.filterIsInstance<String>().distinct())
    }
}

/** Events a desktop gfVPN runtime reports on stdout. */
sealed interface GfVpnDesktopRuntimeEvent {
    /** SOCKS5 is listening with the requested credentials; hosts are the runtime's own upstream servers. */
    data class Ready(val upstreamHosts: List<String>) : GfVpnDesktopRuntimeEvent

    /** Manual verification page served by the runtime on loopback; the user must open it. */
    data class Captcha(val url: String) : GfVpnDesktopRuntimeEvent

    data class Status(val message: String) : GfVpnDesktopRuntimeEvent

    data class Failure(val code: String, val message: String) : GfVpnDesktopRuntimeEvent

    data class Invalid(val reason: String) : GfVpnDesktopRuntimeEvent

    data object Ignored : GfVpnDesktopRuntimeEvent
}
