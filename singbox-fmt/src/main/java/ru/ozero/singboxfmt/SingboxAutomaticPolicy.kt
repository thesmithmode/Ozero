package ru.ozero.singboxfmt

import java.util.Locale

private val countryToken = Regex("(?<![A-Za-z])([A-Z]{2})(?![A-Za-z])")
private val countryCodes = Locale.getISOCountries().toSet() + "UK"

/** Uses the same flag and ISO-token convention as the existing gfVPN catalogue. */
private val ambiguousTokens = setOf("AS", "BE", "BY", "DO", "IN", "IS", "IT", "NO", "ON", "OR", "SS", "TO", "US")

fun singboxCountryFromName(name: String, allowAmbiguousTokens: Boolean = false): String? {
    val points = name.codePoints().toArray()
    for (index in 0 until points.size - 1) {
        val first = points[index] - 0x1F1E6
        val second = points[index + 1] - 0x1F1E6
        if (first in 0..25 && second in 0..25) {
            normalizeSingboxCountry("${'A' + first}${'A' + second}")?.let { return it }
        }
    }
    val explicit = Regex("(?:^|\\s)\\[([A-Z]{2})]|^([A-Z]{2})(?=-[0-9])|^([A-Z]{2})$").find(name)
    explicit?.groupValues?.drop(1)?.firstOrNull { it.isNotEmpty() }?.let { code ->
        if (code != "SS") normalizeSingboxCountry(code)?.let { return it }
    }
    return countryToken.findAll(name).map { it.groupValues[1] }
        .filter { allowAmbiguousTokens || it !in ambiguousTokens }
        .firstNotNullOfOrNull(::normalizeSingboxCountry)
}

fun normalizeSingboxCountry(code: String): String? {
    val upper = code.trim().uppercase(Locale.ROOT)
    if (upper !in countryCodes) return null
    return if (upper == "UK") "GB" else upper
}

fun singboxCountryChoices(names: List<String>, excludedCountries: Set<String>): Set<String> =
    (names.mapNotNull { singboxCountryFromName(it) } + excludedCountries.mapNotNull(::normalizeSingboxCountry)).toSet()

/** Null group retains the legacy all-groups mode. Unknown country remains eligible. */
fun <T, G> filterSingboxAutomaticProfiles(
    profiles: List<T>,
    group: G?,
    excludedCountries: Set<String>,
    limit: Int,
    groupOf: (T) -> G,
    nameOf: (T) -> String,
): List<T> {
    if (limit <= 0) return emptyList()
    val excluded = excludedCountries.mapNotNull(::normalizeSingboxCountry).toSet()
    return profiles.asSequence()
        .filter { group == null || groupOf(it) == group }
        .filter { singboxCountryFromName(nameOf(it)) !in excluded }
        .take(limit)
        .toList()
}
