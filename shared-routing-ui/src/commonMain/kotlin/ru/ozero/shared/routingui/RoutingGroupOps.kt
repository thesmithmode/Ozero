package ru.ozero.shared.routingui

/** Built-in routing presets. */
object RoutingPresets {
    const val RUSSIA_ID = "russia"

    /**
     * «Россия», following Karing's ru.json: what is blocked in Russia, Google/YouTube, Telegram, WhatsApp and
     * Discord go through the VPN; ads and malware blocking are available but off; everything else is direct.
     */
    fun russia(): RoutingConfig = RoutingConfig(
        groups = listOf(
            RoutingGroup(
                id = "ru-ads",
                name = "Реклама",
                enabled = false,
                action = RoutingGroupAction.Block,
                sources = RoutingGroupSources(ruleSets = listOf("geosite:category-ads")),
            ),
            RoutingGroup(
                id = "ru-malware",
                name = "Вредоносные и фишинговые сайты",
                enabled = false,
                action = RoutingGroupAction.Block,
                sources = RoutingGroupSources(
                    ruleSets = listOf(
                        "karing:geosite:malware",
                        "karing:geoip:malware",
                        "karing:geosite:phishing",
                        "karing:geoip:phishing",
                        "karing:geosite:cryptominers",
                    ),
                ),
            ),
            RoutingGroup(
                id = "ru-google",
                name = "Google и YouTube",
                enabled = true,
                action = RoutingGroupAction.Auto,
                sources = RoutingGroupSources(ruleSets = listOf("geosite:google", "geoip:google", "geosite:youtube")),
            ),
            RoutingGroup(
                id = "ru-telegram",
                name = "Telegram",
                enabled = true,
                action = RoutingGroupAction.Auto,
                sources = RoutingGroupSources(
                    ruleSets = listOf("geosite:telegram", "geoip:telegram"),
                    processNames = listOf("Telegram", "telegram-desktop", "Telegram.exe"),
                ),
            ),
            RoutingGroup(
                id = "ru-whatsapp",
                name = "WhatsApp",
                enabled = true,
                action = RoutingGroupAction.Auto,
                sources = RoutingGroupSources(
                    ruleSets = listOf("geosite:whatsapp"),
                    processNames = listOf("WhatsApp", "WhatsApp.exe"),
                ),
            ),
            RoutingGroup(
                id = "ru-discord",
                name = "Discord",
                enabled = true,
                action = RoutingGroupAction.Auto,
                sources = RoutingGroupSources(
                    ruleSets = listOf("geosite:discord"),
                    processNames = listOf("Discord", "discord", "Discord.exe"),
                ),
            ),
            RoutingGroup(
                id = "ru-blocked",
                name = "Заблокировано в России",
                enabled = true,
                action = RoutingGroupAction.Auto,
                sources = RoutingGroupSources(
                    ruleSets = listOf("geosite:ru-blocked", "geoip:ru-blocked", "geoip:ru-blocked-community"),
                ),
            ),
        ),
        finalAction = RoutingGroupAction.Direct,
        privateDirect = true,
    )

    /** Android routes by package ID, so the desktop process selectors are not part of its export. */
    fun russiaForAndroid(): RoutingConfig {
        val preset = russia()
        return preset.copy(
            groups = preset.groups.map { group ->
                group.copy(sources = group.sources.copy(processNames = emptyList()))
            },
        )
    }

    /** Everything through the current engine except private networks (the pre-v3 desktop default). */
    fun fullTunnel(): RoutingConfig = RoutingConfig(finalAction = RoutingGroupAction.Auto, privateDirect = true)
}

/** Pure editing operations used by the routing screens. */
object RoutingGroupOps {
    const val NEW_GROUP_NAME = "Новая группа"

    /**
     * Appends a new, disabled group without sources. It deliberately has no placeholder selector
     * (the old editor invented `ozero-new-rule.exe`, bug N-21); the group is enabled by the user
     * once a source is added.
     */
    fun addGroup(config: RoutingConfig): Pair<RoutingConfig, RoutingGroup> {
        val ids = config.groups.map(RoutingGroup::id).toSet()
        val id = generateSequence(1) { it + 1 }.map { "group-$it" }.first { it !in ids }
        val group = RoutingGroup(id = id, name = NEW_GROUP_NAME, enabled = false, action = RoutingGroupAction.Auto)
        return config.copy(groups = config.groups + group) to group
    }

    fun update(config: RoutingConfig, group: RoutingGroup): RoutingConfig {
        require(config.groups.any { it.id == group.id }) { "Unknown routing group" }
        return config.copy(groups = config.groups.map { if (it.id == group.id) group else it })
    }

    fun remove(config: RoutingConfig, id: String): RoutingConfig =
        config.copy(groups = config.groups.filterNot { it.id == id })

    /** Enables or disables a group; a group without sources cannot be enabled. */
    fun setEnabled(config: RoutingConfig, id: String, enabled: Boolean): RoutingConfig {
        val group = config.groups.firstOrNull { it.id == id } ?: return config
        if (enabled && group.sources.isEmpty()) return config
        return update(config, group.copy(enabled = enabled))
    }

    /** Moves a group one position up (delta = -1) or down (delta = +1); priorities follow list order. */
    fun move(config: RoutingConfig, id: String, delta: Int): RoutingConfig {
        val index = config.groups.indexOfFirst { it.id == id }
        val target = index + delta
        if (index < 0 || target !in config.groups.indices) return config
        val groups = config.groups.toMutableList()
        val moved = groups.removeAt(index)
        groups.add(target, moved)
        return config.copy(groups = groups)
    }

    /** Parses one value per line, trimming blanks and duplicates. */
    fun lines(text: String): List<String> =
        text.split('\n').map(String::trim).filter(String::isNotEmpty).distinct()

    /** Parses a port list such as "443, 8443\n53" into numbers; returns null on any invalid entry. */
    fun parsePorts(text: String): List<Int>? {
        val values = text.split(',', '\n', ' ').map(String::trim).filter(String::isNotEmpty)
        val ports = values.map { it.toIntOrNull()?.takeIf { port -> port in 1..65535 } ?: return null }
        return ports.distinct()
    }
}

/** Migration of the v2 rule editor model (RoutingPolicyModel) to v3 groups. */
object RoutingMigration {
    /**
     * Each v2 rule becomes one group with the same selectors, keeping order (priority descending, stable),
     * enabled flag, action and AND semantics ([matchAll]). v2 had no private-network rule, so
     * [RoutingConfig.privateDirect] stays false to preserve behaviour exactly.
     */
    fun fromV2(model: RoutingPolicyModel, matchAll: (String) -> Boolean = { true }): RoutingConfig = RoutingConfig(
        groups = RoutingPolicyEditorEvents.rulesForDisplay(model).map { rule ->
            RoutingGroup(
                id = rule.id,
                name = rule.id,
                enabled = rule.enabled && rule.hasSelectors() && !rule.isN21Placeholder(),
                action = rule.action.toV3(),
                sources = RoutingGroupSources(
                    domains = rule.domains,
                    domainSuffixes = rule.domainSuffixes,
                    ipCidrs = rule.ipCidrs,
                    processNames = if (rule.isN21Placeholder()) emptyList() else rule.processNames,
                    processPaths = rule.processPaths,
                ),
                matchAll = matchAll(rule.id),
            )
        },
        finalAction = model.defaultAction.toV3(),
        privateDirect = false,
    )

    fun RoutingPolicyTarget.toV3(): RoutingGroupAction = when (kind) {
        RoutingPolicyActionKind.ENGINE -> engineId?.let(RoutingGroupAction::engine) ?: RoutingGroupAction.Auto
        RoutingPolicyActionKind.DIRECT -> RoutingGroupAction.Direct
        RoutingPolicyActionKind.BLOCK -> RoutingGroupAction.Block
    }

    /** A disabled rule whose only selector is the placeholder the old editor inserted (N-21). */
    private fun RoutingPolicyRuleModel.isN21Placeholder(): Boolean =
        processNames == listOf(N21_PLACEHOLDER) &&
            processPaths.isEmpty() &&
            domains.isEmpty() &&
            domainSuffixes.isEmpty() &&
            ipCidrs.isEmpty()

    const val N21_PLACEHOLDER = "ozero-new-rule.exe"
}
