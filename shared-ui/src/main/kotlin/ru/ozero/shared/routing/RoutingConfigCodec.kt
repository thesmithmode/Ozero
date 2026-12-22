package ru.ozero.shared.routing

import java.net.IDN
import java.util.Locale
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import ru.ozero.shared.routingui.DnsProvider
import ru.ozero.shared.routingui.RemoteRuleSet
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingDnsMode
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupActionKind
import ru.ozero.shared.routingui.RoutingGroupSources
import ru.ozero.shared.routingui.RoutingNetwork
import ru.ozero.shared.routingui.RuleSetKind

/**
 * Persistent routing format v3. Desktop handles migration of older formats before calling this codec.
 */
object RoutingConfigCodec {
    const val SCHEMA_VERSION = 3
    const val MAX_JSON_BYTES = 524_288
    private const val MAX_REGEX_LENGTH = 512
    private val ROOT_KEYS = setOf("version", "final", "privateDirect", "groups")
    private val GROUP_KEYS = setOf("id", "name", "enabled", "action", "dnsMode", "matchAll", "sources")
    private val SOURCE_KEYS = setOf(
        "ruleSets", "remoteRuleSets", "domains", "domainSuffixes", "domainKeywords", "domainRegexes", "ipCidrs",
        "ports", "portRanges", "networks", "protocols", "processNames", "processPaths", "userIds",
    )

    /** Parses routing JSON in the shared v3 format. */
    fun fromJson(json: String): RoutingConfig {
        require(json.toByteArray(Charsets.UTF_8).size <= MAX_JSON_BYTES) {
            "Routing policy JSON exceeds the size limit"
        }
        val root = try {
            JSONObject(json)
        } catch (_: JSONException) {
            throw IllegalArgumentException("Routing policy JSON is invalid")
        }
        val version =
            root.opt("version") as? Int ?: throw IllegalArgumentException("Routing policy version is unsupported")
        require(version == SCHEMA_VERSION) { "Routing policy version is unsupported" }
        return parseV3(root)
    }

    fun toJson(config: RoutingConfig): String {
        requireSupportedRoutingAction(config.finalAction)
        config.groups.forEach(::validateGroup)
        val json = JSONObject()
            .put("version", SCHEMA_VERSION)
            .put("final", actionJson(config.finalAction))
            .put("privateDirect", config.privateDirect)
            .put("dnsProvider", config.dnsProvider.name)
            .put(
                "groups",
                JSONArray(
                    config.groups.map { group ->
                        JSONObject()
                            .put("id", group.id)
                            .put("name", group.name)
                            .put("enabled", group.enabled)
                            .put("action", actionJson(group.action))
                            .put("dnsMode", group.dnsMode.name)
                            .put("matchAll", group.matchAll)
                            .put("sources", sourcesJson(group.sources))
                    },
                ),
            )
            .toString(2)
        require(json.toByteArray(Charsets.UTF_8).size <= MAX_JSON_BYTES) {
            "Routing policy JSON exceeds the size limit"
        }
        return json
    }

    private fun parseV3(root: JSONObject): RoutingConfig {
        val keys = if (root.has("dnsProvider")) ROOT_KEYS + "dnsProvider" else ROOT_KEYS
        requireExactKeys(root, keys, "Routing policy")
        val groups = root.arrayValue("groups")
        return RoutingConfig(
            groups = (0 until groups.length()).map { index ->
                val group = groups.get(index) as? JSONObject
                    ?: throw IllegalArgumentException("Routing group has an invalid type")
                requireExactKeys(group, GROUP_KEYS, "Routing group")
                RoutingGroup(
                    id = group.stringValue("id"),
                    name = group.stringValue("name"),
                    enabled = group.booleanValue("enabled"),
                    action = parseAction(group.objectValue("action")),
                    sources = parseSources(group.objectValue("sources")),
                    dnsMode = enumValue<RoutingDnsMode>(group.stringValue("dnsMode")),
                    matchAll = group.booleanValue("matchAll"),
                ).also(::validateGroup)
            },
            finalAction = parseAction(root.objectValue("final")),
            privateDirect = root.booleanValue("privateDirect"),
            dnsProvider = if (root.has("dnsProvider")) {
                enumValue<DnsProvider>(root.stringValue("dnsProvider"))
            } else {
                DnsProvider.ENGINE
            },
        )
    }

    private fun parseAction(value: JSONObject): RoutingGroupAction {
        val kind = enumValue<RoutingGroupActionKind>(value.stringValue("kind"))
        val keys = if (kind == RoutingGroupActionKind.ENGINE) {
            setOf("kind", "engineId")
        } else {
            setOf("kind")
        }
        requireExactKeys(
            value,
            keys,
            "Routing action",
        )
        return RoutingGroupAction(
            kind,
            if (kind ==
                RoutingGroupActionKind.ENGINE
            ) {
                value.stringValue("engineId")
            } else {
                null
            }
        ).also(::requireSupportedRoutingAction)
    }

    private fun actionJson(action: RoutingGroupAction): JSONObject =
        JSONObject().put("kind", action.kind.name).apply { action.engineId?.let { put("engineId", it) } }

    private fun parseSources(value: JSONObject): RoutingGroupSources {
        requireExactKeys(value, SOURCE_KEYS, "Routing group sources")
        val remote = value.arrayValue("remoteRuleSets")
        return RoutingGroupSources(
            ruleSets = value.strings("ruleSets"),
            remoteRuleSets = (0 until remote.length()).map { index ->
                val item = remote.get(index) as? JSONObject
                    ?: throw IllegalArgumentException("Remote rule-set has an invalid type")
                requireExactKeys(item, setOf("id", "url", "kind"), "Remote rule-set")
                RemoteRuleSet(
                    item.stringValue("id"),
                    item.stringValue("url"),
                    enumValue<RuleSetKind>(item.stringValue("kind")),
                )
            },
            domains = value.strings("domains"),
            domainSuffixes = value.strings("domainSuffixes"),
            domainKeywords = value.strings("domainKeywords"),
            domainRegexes = value.strings("domainRegexes"),
            ipCidrs = value.strings("ipCidrs"),
            ports = value.ints("ports"),
            portRanges = value.strings("portRanges"),
            networks = value.strings("networks").map { enumValue<RoutingNetwork>(it) },
            protocols = value.strings("protocols"),
            processNames = value.strings("processNames"),
            processPaths = value.strings("processPaths"),
            userIds = value.ints("userIds"),
        )
    }

    private fun sourcesJson(sources: RoutingGroupSources): JSONObject = JSONObject()
        .put("ruleSets", JSONArray(sources.ruleSets))
        .put(
            "remoteRuleSets",
            JSONArray(
                sources.remoteRuleSets.map {
                    JSONObject().put("id", it.id).put("url", it.url).put("kind", it.kind.name)
                },
            ),
        )
        .put("domains", JSONArray(sources.domains))
        .put("domainSuffixes", JSONArray(sources.domainSuffixes))
        .put("domainKeywords", JSONArray(sources.domainKeywords))
        .put("domainRegexes", JSONArray(sources.domainRegexes))
        .put("ipCidrs", JSONArray(sources.ipCidrs))
        .put("ports", JSONArray(sources.ports))
        .put("portRanges", JSONArray(sources.portRanges))
        .put("networks", JSONArray(sources.networks.map { it.name }))
        .put("protocols", JSONArray(sources.protocols))
        .put("processNames", JSONArray(sources.processNames))
        .put("processPaths", JSONArray(sources.processPaths))
        .put("userIds", JSONArray(sources.userIds))

    /**
     * Desktop-only strictness on top of the shared model: canonical domains and CIDRs, bounded regexes
     * that compile, keyword without whitespace, file-name/absolute-path process selectors.
     */
    fun validateGroup(group: RoutingGroup) {
        requireSupportedRoutingAction(group.action)
        val sources = group.sources
        require(
            sources.domains.all {
                normalizeDomain(it) == it
            }
        ) { "Domains must be canonical" }
        require(sources.domainSuffixes.all { normalizeDomain(it) == it }) {
            "Domain suffixes must be canonical"
        }
        require(
            sources.ipCidrs.all {
                normalizeIpCidr(it) == it
            }
        ) { "IP networks must be canonical CIDR prefixes" }
        require(sources.domainKeywords.all { keyword -> keyword.none { it.isWhitespace() || it.isISOControl() } }) {
            "Domain keywords must not contain whitespace"
        }
        require(
            sources.domainRegexes.all { regex ->
                regex.length <= MAX_REGEX_LENGTH && runCatching { Regex(regex) }.isSuccess
            },
        ) { "Domain regex is invalid" }
        require(sources.processNames.all(::isProcessName)) {
            "Process names must be file names"
        }
        require(sources.processPaths.all(::isProcessPath)) { "Process paths must be absolute" }
    }

    /** Canonicalises user input for a domain-like selector; returns null when the value is not a domain. */
    fun canonicalDomain(value: String): String? = runCatching {
        normalizeDomain(value.trim().lowercase().removePrefix(".").removeSuffix("."))
    }.getOrNull()

    /** Canonicalises a CIDR or single IP (which becomes /32 or /128); returns null when invalid. */
    fun canonicalCidr(value: String): String? {
        val trimmed = value.trim()
        val withPrefix = if ('/' in trimmed) {
            trimmed
        } else if (':' in trimmed) {
            "$trimmed/128"
        } else {
            "$trimmed/32"
        }
        return runCatching { normalizeIpCidr(withPrefix) }.getOrNull()
    }

    private val WINDOWS_ABSOLUTE_PATH = Regex("(?:[A-Za-z]:[\\\\/]|\\\\\\\\)[^\\u0000-\\u001f\\u007f]{1,2046}")
    private val PROCESS_NAME = Regex("[^/\\\\\\u0000-\\u001f\\u007f]{1,255}")

    private fun normalizeDomain(value: String): String {
        require(
            value.length <= 2048 &&
                value == value.trim() &&
                value.isNotEmpty() &&
                !value.startsWith('.') &&
                !value.endsWith('.'),
        ) { "Domain selector is invalid" }
        val ascii = try {
            IDN.toASCII(value, IDN.USE_STD3_ASCII_RULES).lowercase(Locale.ROOT)
        } catch (_: IllegalArgumentException) {
            throw IllegalArgumentException("Domain selector is invalid")
        }
        require(RoutingHostname.isValidAscii(ascii)) { "Domain selector is invalid" }
        require(runCatching { RoutingAddresses.ip(ascii) }.isFailure) { "Domain selector must not be an IP address" }
        return ascii
    }

    private fun normalizeIpCidr(value: String): String {
        require(value.length <= 128 && value == value.trim() && '/' in value) {
            "IP selector must be a CIDR prefix"
        }
        return try {
            RoutingAddresses.network(value).prefix
        } catch (_: IllegalArgumentException) {
            throw IllegalArgumentException("IP selector must be a numeric CIDR prefix")
        }
    }

    private fun isProcessName(value: String): Boolean =
        value.length <= 2048 && value == value.trim() && PROCESS_NAME.matches(value)

    private fun isProcessPath(value: String): Boolean =
        value.length <= 2048 &&
            value == value.trim() &&
            (value.startsWith('/') || WINDOWS_ABSOLUTE_PATH.matches(value)) &&
            value.none(Char::isISOControl)

    private inline fun <reified T : Enum<T>> enumValue(value: String): T =
        runCatching {
            enumValueOf<T>(value)
        }.getOrElse { throw IllegalArgumentException("Routing policy enum value is unsupported") }

    private fun requireExactKeys(value: JSONObject, allowed: Set<String>, description: String) {
        require(value.keys().asSequence().toSet() == allowed) { "$description has missing or unsupported fields" }
    }
}

private fun JSONObject.stringValue(key: String): String =
    opt(key) as? String ?: throw IllegalArgumentException("Routing policy field has an invalid type")

private fun JSONObject.booleanValue(key: String): Boolean =
    opt(key) as? Boolean ?: throw IllegalArgumentException("Routing policy field has an invalid type")

private fun JSONObject.objectValue(key: String): JSONObject =
    opt(key) as? JSONObject ?: throw IllegalArgumentException("Routing policy field has an invalid type")

private fun JSONObject.arrayValue(key: String): JSONArray =
    opt(key) as? JSONArray ?: throw IllegalArgumentException("Routing policy field has an invalid type")

private fun JSONObject.strings(key: String): List<String> {
    val values = arrayValue(key)
    return (0 until values.length()).map {
        values.get(it) as? String ?: throw IllegalArgumentException("Routing selector values must be strings")
    }
}

private fun JSONObject.ints(key: String): List<Int> {
    val values = arrayValue(key)
    return (0 until values.length()).map {
        values.get(it) as? Int ?: throw IllegalArgumentException("Routing selector values must be integers")
    }
}

/** Removed engines must never be silently replaced by the active engine or a direct route. */
fun requireSupportedRoutingAction(action: RoutingGroupAction) {
    require(!action.engineId.equals("masterdns", ignoreCase = true)) {
        "MasterDNS is no longer available as a routing engine"
    }
}
