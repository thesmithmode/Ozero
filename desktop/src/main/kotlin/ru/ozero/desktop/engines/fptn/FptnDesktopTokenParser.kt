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

object FptnDesktopTokenParser {
    private const val MAX_ENCODED_CHARS = 2 * 1024 * 1024
    private const val MAX_DECOMPRESSED_BYTES = 1024 * 1024
    private const val MAX_NATIVE_HOST_BYTES = 253
    private const val MAX_NATIVE_CREDENTIAL_BYTES = 16 * 1024
    private const val MAX_NATIVE_FINGERPRINT_BYTES = 128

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
                    username = nativeInput(root.getString("username"), MAX_NATIVE_CREDENTIAL_BYTES),
                    password = nativeInput(root.getString("password"), MAX_NATIVE_CREDENTIAL_BYTES),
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
                host = nativeInput(server.getString("host"), MAX_NATIVE_HOST_BYTES).also { require(it.isNotBlank()) },
                port = parsePort(server.get("port")),
                md5Fingerprint = nativeInput(
                    server.optString("md5_fingerprint", ""), MAX_NATIVE_FINGERPRINT_BYTES, allowEmpty = true,
                ),
                countryCode = countryCode,
            )
        }

    /** Match actual native FPTN host API bounds before the token is committed. */
    private fun nativeInput(value: String, maximumBytes: Int, allowEmpty: Boolean = false): String {
        require((allowEmpty || value.isNotEmpty()) && '\u0000' !in value) { "Invalid FPTN token field" }
        val bytes = value.encodeToByteArray(throwOnInvalidSequence = true)
        try {
            require(bytes.size <= maximumBytes) { "Invalid FPTN token field length" }
        } finally {
            bytes.fill(0)
        }
        return value
    }

    private fun parsePort(value: Any): Int {
        val port = when (value) {
            is Number -> value.toString().toBigDecimal().intValueExact()
            is String -> value.toIntOrNull()
            else -> null
        }
        require(port != null && port in 1..65535) { "Invalid FPTN server port" }
        return port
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
            require(total <= maxBytes) { "token exceeds size limit" }
        }
        return output.copyOf(total)
    }
}
