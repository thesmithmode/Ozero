package ru.ozero.singboxsubscription.parser

import java.util.Base64
import ru.ozero.singboxfmt.AbstractBean

object Base64BundleParser {
    fun parse(encoded: String, onRejectedModern: () -> Unit = {}): List<AbstractBean> {
        val cleaned = encoded.trim()
        val decoded = decodeVariants(cleaned) ?: return emptyList()
        return RawShareLinksParser.parseSubscription(decoded, onRejectedModern)
    }

    private fun decodeVariants(text: String): String? {
        val urlSafeFirst = text.any { it == '-' || it == '_' }
        return if (urlSafeFirst) {
            tryDecode(text, urlSafe = true) ?: tryDecode(text, urlSafe = false)
        } else {
            tryDecode(text, urlSafe = false) ?: tryDecode(text, urlSafe = true)
        }
    }

    private fun tryDecode(text: String, urlSafe: Boolean): String? =
        runCatching {
            val padded = padBase64(text)
            val decoder = if (urlSafe) Base64.getUrlDecoder() else Base64.getMimeDecoder()
            decoder.decode(padded).toString(Charsets.UTF_8)
        }.getOrNull()

    private fun padBase64(s: String): String {
        val rem = s.length % 4
        return if (rem == 0) s else s + "=".repeat(4 - rem)
    }
}
