package ru.ozero.singboxfmt

import java.security.MessageDigest

/** The catalog must come from the trusted, bundled public preset list. */
object BuiltinSubscriptionPolicy {
    fun key(url: String, presetUrls: List<String>): String? {
        val normalized = url.trim()
        if (normalized.isEmpty() || presetUrls.none { it.trim() == normalized }) return null
        return digest(normalized)
    }

    fun missing(
        presetUrls: List<String>,
        existingUrls: List<String>,
        previouslyAddedKeys: Set<String>,
        automatic: Boolean,
    ): List<String> {
        val existing = existingUrls.mapTo(mutableSetOf()) { it.trim() }
        return presetUrls.asSequence().map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            .filterNot { it in existing }
            .filterNot { automatic && digest(it) in previouslyAddedKeys }
            .toList()
    }

    private fun digest(url: String): String = MessageDigest.getInstance("SHA-256")
        .digest(url.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
