package ru.ozero.singboxfmt

object BuiltinSubscriptionIdentity {
    data class Preset(
        val provider: String,
        val id: String,
        val url: String,
        val previousUrls: List<String> = emptyList(),
    ) {
        val key: String get() = "builtin:$provider:$id"
    }

    fun find(url: String, catalog: List<Preset>): Preset? = catalogIndex(catalog)[url.trim()]

    fun migrate(keys: Set<String>, catalog: List<Preset>): Set<String> {
        val aliases = catalogIndex(catalog).mapKeys { (url, _) ->
            requireNotNull(BuiltinSubscriptionPolicy.key(url, listOf(url)))
        }
        return keys.mapTo(mutableSetOf()) { aliases[it]?.key ?: it }
    }

    private fun catalogIndex(catalog: List<Preset>): Map<String, Preset> {
        val identifiers = mutableSetOf<String>()
        val result = mutableMapOf<String, Preset>()
        val validId = Regex("[a-z0-9][a-z0-9._-]{0,63}")
        catalog.forEach { preset ->
            require(validId.matches(preset.provider) && validId.matches(preset.id))
            require(identifiers.add(preset.key))
            (preset.previousUrls + preset.url).forEach { rawUrl ->
                val url = rawUrl.trim()
                require(url.isNotEmpty() && result.putIfAbsent(url, preset) == null)
            }
        }
        return result
    }
}
