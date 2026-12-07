package ru.ozero.desktop.engines.fptn

import org.brotli.dec.BrotliInputStream
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.Locale
import ru.ozero.desktop.settings.DesktopApplicationExceptionLogging

/** Parsed FPTN credentials. Do not log or persist token values as plaintext. */
data class FptnDesktopToken(
    val version: Int,
    val username: String,
    val password: String,
    val servers: List<FptnDesktopServer>,
) {
    override fun toString(): String =
        "FptnDesktopToken(credentials=redacted, config=redacted)"
}

data class FptnDesktopServer(
    val name: String,
    val host: String,
    val port: Int,
    val md5Fingerprint: String,
    val countryCode: String?,
) {
    override fun toString(): String =
        "FptnDesktopServer(config=redacted)"
}

sealed interface FptnTokenParseResult {
    data class Parsed(val token: FptnDesktopToken) : FptnTokenParseResult
    data object UnsupportedScheme : FptnTokenParseResult
    data object InvalidToken : FptnTokenParseResult
}

enum class FptnDesktopRuntimeState { TOKEN_PARSE_ONLY }

/** Desktop capability contract; token parsing does not make a packet tunnel available. */
data class FptnDesktopRuntimeAvailability(
    val state: FptnDesktopRuntimeState,
    val connectionUnavailableReason: String,
) {
    val tokenParsingAvailable: Boolean
        get() = true

    val hostPacketRuntimeAvailable: Boolean
        get() = false

    val canConnect: Boolean
        get() = false

    override fun toString(): String =
        "FptnDesktopRuntimeAvailability(state=$state, tokenParsingAvailable=true, " +
            "hostPacketRuntimeAvailable=false, canConnect=false)"

    companion object {
        val TOKEN_PARSE_ONLY = FptnDesktopRuntimeAvailability(
            state = FptnDesktopRuntimeState.TOKEN_PARSE_ONLY,
            connectionUnavailableReason =
            "No host packet runtime/API is staged. The available CLI passes token credentials " +
                "in argv, and the Android GPL JNI/TUN runtime is not a desktop packet API and is not used here.",
        )
    }
}

/** Parser only; this does not imply that the FPTN transport is supported on desktop. */
object FptnDesktopTokenParser {
    private const val MAX_ENCODED_CHARS = 2 * 1024 * 1024
    private const val MAX_DECOMPRESSED_BYTES = 1024 * 1024

    fun parse(raw: String): FptnTokenParseResult {
        if (raw.length > MAX_ENCODED_CHARS) return FptnTokenParseResult.InvalidToken

        val (encoded, compressed) = when {
            raw.startsWith("fptn:") -> raw.removePrefix("fptn:") to false
            raw.startsWith("fptnb:") -> raw.removePrefix("fptnb:") to true
            else -> return FptnTokenParseResult.UnsupportedScheme
        }

        return try {
            val compactBase64 = encoded.filterNot(Char::isWhitespace)
            val bytes = Base64.getDecoder().decode(compactBase64)
            if (bytes.size > MAX_DECOMPRESSED_BYTES) {
                return FptnTokenParseResult.InvalidToken
            }
            val jsonBytes = if (compressed) {
                BrotliInputStream(ByteArrayInputStream(bytes)).use {
                    readBounded(it, MAX_DECOMPRESSED_BYTES)
                }
            } else {
                bytes
            }
            parseJson(String(jsonBytes, StandardCharsets.UTF_8))
                ?.let(FptnTokenParseResult::Parsed)
                ?: FptnTokenParseResult.InvalidToken
        } catch (failure: Exception) {
            DesktopApplicationExceptionLogging.recordCaught("FPTN", "Decode FPTN token", failure)
            FptnTokenParseResult.InvalidToken
        }
    }

    private fun parseJson(json: String): FptnDesktopToken? {
        return try {
            val root = JSONObject(json)
            val regular = root.getJSONArray("servers")
            val censored = if (root.isNull("censored_zone_servers")) {
                JSONArray()
            } else {
                root.getJSONArray("censored_zone_servers")
            }
            val servers = (parseServers(regular) + parseServers(censored)).distinct()
            if (servers.isEmpty()) {
                null
            } else {
                FptnDesktopToken(
                    version = root.optInt("version", 1),
                    username = root.getString("username"),
                    password = root.getString("password"),
                    servers = servers,
                )
            }
        } catch (failure: Exception) {
            DesktopApplicationExceptionLogging.recordCaught("FPTN", "Parse FPTN token payload", failure)
            null
        }
    }

    private fun parseServers(array: JSONArray): List<FptnDesktopServer> =
        (0 until array.length()).map { index ->
            val server = array.getJSONObject(index)
            val countryCode = (
                server.optNullableString("country_code")
                    ?: server.optNullableString("countryCode")
                ).normalizedCountryCode()
            FptnDesktopServer(
                name = server.getString("name"),
                host = server.getString("host"),
                port = server.getInt("port"),
                md5Fingerprint = server.optString("md5_fingerprint", ""),
                countryCode = countryCode,
            )
        }

    private fun JSONObject.optNullableString(name: String): String? =
        if (has(name) && !isNull(name)) optString(name).takeIf(String::isNotBlank) else null

    private fun String?.normalizedCountryCode(): String? =
        this?.trim()?.uppercase(Locale.ROOT)?.takeIf { value ->
            value.length == 2 && value.all { it in 'A'..'Z' }
        }

    private fun readBounded(input: InputStream, maxBytes: Int): ByteArray {
        val output = ByteArray(maxBytes + 1)
        var total = 0
        while (true) {
            val read = input.read(output, total, output.size - total)
            if (read <= 0) break
            total += read
            if (total > maxBytes) throw IllegalArgumentException("token exceeds size limit")
        }
        return output.copyOf(total)
    }
}
