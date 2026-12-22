package ru.ozero.shared.routingui

/**
 * Routing model v3: Karing-style rule groups.
 *
 * A group matches when ANY of its sources matches (or ALL selector kinds when [RoutingGroup.matchAll]
 * is set, which preserves v2 rules). Groups are evaluated top to bottom; the first match wins. Unmatched
 * traffic follows [RoutingConfig.finalAction]. The model is platform-neutral and shared by Android and
 * desktop; only the desktop compiles it to sing-box today.
 */
enum class RoutingGroupActionKind {
    /** The engine that is currently connected («Текущий движок»). */
    AUTO,

    /** A specific engine. */
    ENGINE,
    DIRECT,
    BLOCK,
}

data class RoutingGroupAction(
    val kind: RoutingGroupActionKind,
    val engineId: String? = null,
) {
    init {
        require((kind == RoutingGroupActionKind.ENGINE) == (engineId != null)) {
            "Only ENGINE actions carry an engine identifier"
        }
        require(engineId == null || RoutingModelRules.isIdentifier(engineId)) { "Engine identifier is invalid" }
    }

    companion object {
        val Auto = RoutingGroupAction(RoutingGroupActionKind.AUTO)
        val Direct = RoutingGroupAction(RoutingGroupActionKind.DIRECT)
        val Block = RoutingGroupAction(RoutingGroupActionKind.BLOCK)
        fun engine(engineId: String) = RoutingGroupAction(RoutingGroupActionKind.ENGINE, engineId)
    }
}

/** Which DNS resolves names matched by a group. AUTO = direct DNS for DIRECT groups, tunnel DNS otherwise. */
enum class RoutingDnsMode {
    AUTO,
    DIRECT,
    TUNNEL,
}

/**
 * DNS resolver used for routed traffic. ENGINE preserves the engine's existing DNS policy.
 * HTTPS endpoints use a numeric address for bootstrap and the hostname for TLS verification.
 */
enum class DnsProvider(
    val title: String,
    val endpoint: String?,
    val bootstrapAddress: String?,
    val tlsName: String?,
) {
    ENGINE("По умолчанию движка", null, null, null),
    CLOUDFLARE("Cloudflare", "https://cloudflare-dns.com/dns-query", "1.1.1.1", "cloudflare-dns.com"),
    GOOGLE("Google", "https://dns.google/dns-query", "8.8.8.8", "dns.google"),
    QUAD9("Quad9", "https://dns.quad9.net/dns-query", "9.9.9.9", "dns.quad9.net"),
    ADGUARD("AdGuard", "https://dns.adguard-dns.com/dns-query", "94.140.14.14", "dns.adguard-dns.com"),
}

enum class RoutingNetwork(val singboxName: String) {
    TCP("tcp"),
    UDP("udp"),
}

/** Whether a rule-set carries domains (usable in DNS rules) or IP prefixes (route rules only). */
enum class RuleSetKind {
    DOMAIN,
    IP,
}

/** A user-supplied binary sing-box rule-set downloaded by Ozero over HTTPS. */
data class RemoteRuleSet(
    val id: String,
    val url: String,
    val kind: RuleSetKind,
) {
    init {
        require(RoutingModelRules.isIdentifier(id)) { "Remote rule-set identifier is invalid" }
        require(RoutingModelRules.isHttpsUrl(url)) { "Remote rule-set URL must be an HTTPS URL" }
    }

    /** Tag used for the rule-set inside the generated sing-box configuration. */
    val tag: String get() = "remote-$id"
}

data class RoutingGroupSources(
    /** Catalog identifiers such as `geosite:ru-blocked` or `geoip:telegram` (see [RuleSetCatalog]). */
    val ruleSets: List<String> = emptyList(),
    val remoteRuleSets: List<RemoteRuleSet> = emptyList(),
    val domains: List<String> = emptyList(),
    val domainSuffixes: List<String> = emptyList(),
    val domainKeywords: List<String> = emptyList(),
    val domainRegexes: List<String> = emptyList(),
    val ipCidrs: List<String> = emptyList(),
    val ports: List<Int> = emptyList(),
    /** Inclusive ranges in sing-box syntax `1000:2000`. */
    val portRanges: List<String> = emptyList(),
    val networks: List<RoutingNetwork> = emptyList(),
    /** Sniffed protocols: http, tls, quic, stun, dns, bittorrent, dtls, ssh, rdp, ntp. */
    val protocols: List<String> = emptyList(),
    val processNames: List<String> = emptyList(),
    val processPaths: List<String> = emptyList(),
    /** Linux user IDs; matches traffic of daemons that run as another user. */
    val userIds: List<Int> = emptyList(),
) {
    init {
        val textLists = listOf(
            ruleSets, domains, domainSuffixes, domainKeywords, domainRegexes, ipCidrs, portRanges, protocols,
            processNames, processPaths,
        )
        require(textLists.all(RoutingModelRules::isValidValues)) { "A routing source list is invalid" }
        require(ruleSets.all { RuleSetCatalog.find(it) != null }) { "Unknown rule-set in a routing group" }
        require(
            remoteRuleSets.size <= RoutingModelRules.MAX_VALUES &&
                remoteRuleSets.map { it.id }.distinct().size == remoteRuleSets.size,
        ) {
            "Remote rule-sets must be unique"
        }
        require(
            ports.size <= RoutingModelRules.MAX_VALUES &&
                ports.all { it in 1..65535 } &&
                ports.distinct().size == ports.size,
        ) {
            "Ports must be unique numbers in 1..65535"
        }
        require(portRanges.all(RoutingModelRules::isPortRange)) { "Port range must look like 1000:2000" }
        require(networks.distinct().size == networks.size) { "Networks must be unique" }
        require(protocols.all { it in RoutingModelRules.PROTOCOLS }) { "Unsupported sniffed protocol" }
        require(
            userIds.size <= RoutingModelRules.MAX_VALUES &&
                userIds.all { it >= 0 } &&
                userIds.distinct().size == userIds.size,
        ) {
            "User IDs must be unique non-negative numbers"
        }
    }

    fun isEmpty(): Boolean = matcherCount() == 0

    /** Number of non-empty matcher kinds. */
    fun matcherCount(): Int = listOf(
        ruleSets.isNotEmpty() || remoteRuleSets.isNotEmpty(),
        domains.isNotEmpty(),
        domainSuffixes.isNotEmpty(),
        domainKeywords.isNotEmpty(),
        domainRegexes.isNotEmpty(),
        ipCidrs.isNotEmpty(),
        ports.isNotEmpty() || portRanges.isNotEmpty(),
        networks.isNotEmpty(),
        protocols.isNotEmpty(),
        processNames.isNotEmpty(),
        processPaths.isNotEmpty(),
        userIds.isNotEmpty(),
    ).count { it }
}

data class RoutingGroup(
    val id: String,
    val name: String,
    val enabled: Boolean,
    val action: RoutingGroupAction,
    val sources: RoutingGroupSources = RoutingGroupSources(),
    val dnsMode: RoutingDnsMode = RoutingDnsMode.AUTO,
    /** v2 compatibility: every selector kind must match (AND) instead of any (OR). */
    val matchAll: Boolean = false,
) {
    init {
        require(RoutingModelRules.isIdentifier(id)) { "Routing group identifier is invalid" }
        require(name.isNotBlank() && name == name.trim() && name.length <= RoutingModelRules.MAX_NAME_LENGTH) {
            "Routing group name must be 1..${RoutingModelRules.MAX_NAME_LENGTH} visible characters"
        }
        require(!enabled || !sources.isEmpty()) { "An enabled routing group needs at least one source" }
    }

    /** DNS that resolves names of this group after AUTO is applied. */
    val effectiveDnsMode: RoutingDnsMode
        get() = when (dnsMode) {
            RoutingDnsMode.AUTO -> if (action.kind == RoutingGroupActionKind.DIRECT) {
                RoutingDnsMode.DIRECT
            } else {
                RoutingDnsMode.TUNNEL
            }
            else -> dnsMode
        }
}

data class RoutingConfig(
    val groups: List<RoutingGroup> = emptyList(),
    val finalAction: RoutingGroupAction = RoutingGroupAction.Auto,
    /** Route private and loopback destinations (LAN, 10/8, 192.168/16, fe80::/10, ...) directly. */
    val privateDirect: Boolean = true,
    /** Encrypted DNS for tunnel lookups; per-group DNS mode still determines the route. */
    val dnsProvider: DnsProvider = DnsProvider.ENGINE,
) {
    init {
        require(groups.size <= RoutingModelRules.MAX_GROUPS) { "Too many routing groups" }
        require(groups.map(RoutingGroup::id).distinct().size == groups.size) { "Routing group IDs must be unique" }
        val remoteRuleSets = groups.flatMap { it.sources.remoteRuleSets }
        require(
            remoteRuleSets.groupBy(RemoteRuleSet::id).values.all { definitions ->
                definitions.distinct().size == 1
            },
        ) {
            "A remote rule-set identifier cannot refer to different definitions"
        }
    }

    val enabledGroups: List<RoutingGroup> get() = groups.filter(RoutingGroup::enabled)
}

object RoutingModelRules {
    const val MAX_GROUPS = 256
    const val MAX_VALUES = 128
    const val MAX_VALUE_LENGTH = 2_048
    const val MAX_NAME_LENGTH = 64
    val PROTOCOLS = setOf("http", "tls", "quic", "stun", "dns", "bittorrent", "dtls", "ssh", "rdp", "ntp")
    private val IDENTIFIER = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")
    private val PORT_RANGE = Regex("(\\d{1,5})?:(\\d{1,5})?")
    private val HTTPS_URL = Regex("https://[A-Za-z0-9.-]+(:\\d{1,5})?(/[\\x21-\\x7e]*)?")

    fun isIdentifier(value: String): Boolean = IDENTIFIER.matches(value)

    fun isValidValues(values: List<String>): Boolean =
        values.size <= MAX_VALUES &&
            values.all { it.isNotBlank() && it == it.trim() && it.length <= MAX_VALUE_LENGTH } &&
            values.distinct().size == values.size

    fun isPortRange(value: String): Boolean {
        val match = PORT_RANGE.matchEntire(value) ?: return false
        val start = match.groupValues[1].takeIf(String::isNotEmpty)?.toInt()
        val end = match.groupValues[2].takeIf(String::isNotEmpty)?.toInt()
        if (start == null && end == null) return false
        if (start != null && start !in 1..65535) return false
        if (end != null && end !in 1..65535) return false
        return start == null || end == null || start <= end
    }

    fun isHttpsUrl(value: String): Boolean = value.length <= MAX_VALUE_LENGTH && HTTPS_URL.matches(value)
}
