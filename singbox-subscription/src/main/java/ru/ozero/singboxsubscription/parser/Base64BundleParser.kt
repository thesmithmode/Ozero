package ru.ozero.singboxsubscription.parser

import java.nio.ByteBuffer
import java.util.Base64
import ru.ozero.singboxfmt.AbstractBean

object Base64BundleParser {
    fun parse(encoded: String, onRejectedModern: () -> Unit = {}): List<AbstractBean> {
        val cleaned = encoded.trim().filterNot { it == ' ' || it in '\t'..'\r' }.removePrefix("\uFEFF")
        val bytes = decodeVariants(cleaned) ?: return emptyList()
        val decoded = runCatching { Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString() }
            .getOrNull() ?: return emptyList()
        return RawShareLinksParser.parseSubscription(decoded, onRejectedModern)
    }

    private fun decodeVariants(text: String): ByteArray? {
        val urlSafeFirst = text.any { it == '-' || it == '_' }
        return if (urlSafeFirst) {
            tryDecode(text, urlSafe = true) ?: if (text.substringBefore('=').none { it == '-' || it == '_' }) {
                tryDecode(text, urlSafe = false)
            } else {
                null
            }
        } else {
            tryDecode(text, urlSafe = false) ?: tryDecode(text, urlSafe = true)
        }
    }

    private fun tryDecode(text: String, urlSafe: Boolean): ByteArray? =
        runCatching {
            val padded = padBase64(text)
            val decoder = if (urlSafe) Base64.getUrlDecoder() else Base64.getMimeDecoder()
            decoder.decode(padded)
        }.getOrNull()

    private fun padBase64(s: String): String {
        val rem = s.length % 4
        return if (rem == 0) s else s + "=".repeat(4 - rem)
    }
}
