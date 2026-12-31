package ru.ozero.singboxfmt

/** Only explicitly approved, app-bundled subscription bodies. Mirror aliases do not convey approval. */
class BundledSubscriptionProfiles(approved: Map<BuiltinSubscriptionIdentity.Preset, String>) {
    private val sources = approved.toMap()

    fun body(provider: String, id: String, url: String): String? {
        if (sources.isEmpty()) return null
        val source = BuiltinSubscriptionIdentity.find(url, sources.keys.toList()) ?: return null
        if (source.provider != provider || source.id != id || source.url != url) return null
        return sources[source]?.takeIf { it.isNotBlank() }
    }

    companion object {
        val bundled = BundledSubscriptionProfiles(emptyMap())
    }
}
