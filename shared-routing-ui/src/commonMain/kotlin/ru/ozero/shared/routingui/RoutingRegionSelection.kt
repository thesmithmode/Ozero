package ru.ozero.shared.routingui

/** Regional IP and domain rules added by the country picker. */
object RoutingRegionSelection {
    const val GROUP_ID_PREFIX = "region-auto-"

    fun selectedCountry(config: RoutingConfig): String? = config.groups.asReversed()
        .firstOrNull { group ->
            countryCode(group.id)?.let { code ->
                group == generatedGroup(code, directAllowed = true) ||
                    group == generatedGroup(code, directAllowed = false)
            } == true
        }?.let { group -> countryCode(group.id) }

    data class SelectionResult(val config: RoutingConfig, val error: String? = null)

    fun prepare(config: RoutingConfig, countryCode: String?, directAllowed: Boolean): SelectionResult {
        val normalized = countryCode?.lowercase()?.also {
            require(ISO2.matches(it)) { "Country code must be ISO 3166-1 alpha-2" }
        }
        val retained = config.groups.filterNot(::isUneditedGeneratedGroup)
        if (normalized == null) return SelectionResult(config.copy(groups = retained))
        val next = generatedGroup(normalized, directAllowed)
        if (retained.any { it.id == next.id }) {
            return SelectionResult(config, "A user group already uses this region ID.")
        }
        val remoteIds = retained.flatMap { it.sources.remoteRuleSets }.associateBy { it.id }
        val collision = next.sources.remoteRuleSets.firstOrNull { remote ->
            remoteIds[remote.id]?.let { it != remote } == true
        }
        if (collision != null) {
            return SelectionResult(config, "A different rule-set already uses ID ${collision.id}.")
        }
        if (retained.size >= RoutingModelRules.MAX_GROUPS) {
            return SelectionResult(config, "There is no room for another routing group.")
        }
        val usesDefaultRussiaPreset = directAllowed && config == RoutingPresets.russia()
        return SelectionResult(
            config.copy(
                groups = retained + next,
                finalAction = if (usesDefaultRussiaPreset) RoutingGroupAction.Auto else config.finalAction,
            ),
        )
    }

    /** Adds the selected country's rule group while retaining every edited regional and user group. */
    fun select(config: RoutingConfig, countryCode: String?, directAllowed: Boolean): RoutingConfig =
        prepare(config, countryCode, directAllowed).config

    private fun generatedGroup(code: String, directAllowed: Boolean): RoutingGroup = RoutingGroup(
        id = GROUP_ID_PREFIX + code,
        name = "Регион ${code.uppercase()}",
        enabled = true,
        // Windows keeps regional matching useful through the active tunnel until Direct has safe protection.
        action = if (directAllowed) RoutingGroupAction.Direct else RoutingGroupAction.Auto,
        sources = regionSources(code),
    )

    private fun regionSources(code: String): RoutingGroupSources {
        if (code == "ru") return RoutingGroupSources(ruleSets = listOf("geoip:ru", "geosite:category-ru"))
        val remote = mutableListOf(
            RemoteRuleSet(
                id = "region-geoip-$code",
                url = "https://raw.githubusercontent.com/Loyalsoldier/geoip/release/srs/$code.srs",
                kind = RuleSetKind.IP,
            ),
        )
        val geosite = when (code) {
            "cn" -> "cn"
            "ir" -> "category-ir"
            else -> null
        }
        if (geosite != null) {
            remote += RemoteRuleSet(
                id = "region-geosite-$code",
                url = "https://raw.githubusercontent.com/MetaCubeX/meta-rules-dat/" +
                    "$GEOSITE_SOURCE_COMMIT/geo/geosite/$geosite.srs",
                kind = RuleSetKind.DOMAIN,
            )
        }
        return RoutingGroupSources(remoteRuleSets = remote)
    }

    private fun isUneditedGeneratedGroup(group: RoutingGroup): Boolean {
        val code = countryCode(group.id) ?: return false
        return group == generatedGroup(code, directAllowed = true) ||
            group == generatedGroup(code, directAllowed = false)
    }

    private fun countryCode(id: String): String? = id.takeIf { it.startsWith(GROUP_ID_PREFIX) }
        ?.removePrefix(GROUP_ID_PREFIX)
        ?.takeIf(ISO2::matches)

    private val ISO2 = Regex("[a-z]{2}")

    private const val GEOSITE_SOURCE_COMMIT = "96515f9ae379c7d22e6a0c6d09ce1c744dc73968"
}
