package ru.ozero.desktop.vpn.routing

import java.net.IDN
import java.util.Locale
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

enum class DesktopRoutingAction {
    ENGINE,
    DIRECT,
    BLOCK,
}

enum class DesktopRoutingMatchMode {
    ALL,
    ANY,
}

data class DesktopRoutingEngineOutbound(
    val tag: String,
    val isBridge: Boolean = false,
) {
    init {
        require(DesktopRoutingPolicySingboxCompiler.isValidOutboundTag(tag)) { "A sing-box outbound tag is invalid" }
    }
}

data class DesktopRoutingRule(
    val id: String,
    val priority: Int,
    val enabled: Boolean,
    val processNames: List<String> = emptyList(),
    val processPaths: List<String> = emptyList(),
    val domains: List<String> = emptyList(),
    val domainSuffixes: List<String> = emptyList(),
    val ipCidrs: List<String> = emptyList(),
    val action: DesktopRoutingAction,
    val engineId: String? = null,
    val matchMode: DesktopRoutingMatchMode = DesktopRoutingMatchMode.ALL,
) {
    init {
        require(DesktopRoutingPolicyJson.isRoutingIdentifier(id)) { "Routing rule ID is invalid" }
        require(priority in 0..DesktopRoutingPolicyJson.MAX_RULE_PRIORITY) {
            "Routing priority is outside the supported range"
        }
        require(
            listOf(processNames, processPaths, domains, domainSuffixes, ipCidrs).all {
                it.size <= DesktopRoutingPolicyJson.MAX_VALUES_PER_SELECTOR
            }
        ) {
            "A routing selector contains too many values"
        }
        require(
            processNames.all { DesktopRoutingPolicyJson.isProcessName(it) } &&
                processNames.distinct().size == processNames.size,
        ) {
            "Process names must be unique file names"
        }
        require(
            processPaths.all { DesktopRoutingPolicyJson.isProcessPath(it) } &&
                processPaths.distinct().size == processPaths.size,
        ) {
            "Process paths must be unique absolute paths"
        }
        require(
            domains.all { DesktopRoutingPolicyJson.normalizeDomain(it) == it } &&
                domains.distinct().size == domains.size,
        ) {
            "Domains must be unique canonical domain names"
        }
        require(
            domainSuffixes.all { DesktopRoutingPolicyJson.normalizeDomain(it) == it } &&
                domainSuffixes.distinct().size == domainSuffixes.size,
        ) {
            "Domain suffixes must be unique canonical domain names"
        }
        require(
            ipCidrs.all { DesktopRoutingPolicyJson.normalizeIpCidr(it) == it } &&
                ipCidrs.distinct().size == ipCidrs.size,
        ) {
            "IP networks must be unique canonical CIDR prefixes"
        }
        require(
            processNames.isNotEmpty() ||
                processPaths.isNotEmpty() ||
                domains.isNotEmpty() ||
                domainSuffixes.isNotEmpty() ||
                ipCidrs.isNotEmpty()
        ) { "A routing rule must contain at least one selector" }
        require(engineId == null || DesktopRoutingPolicyJson.isRoutingIdentifier(engineId)) {
            "Routing engine identifier is invalid"
        }
        require(action == DesktopRoutingAction.ENGINE || engineId == null) {
            "Only ENGINE rules may select an engine"
        }
    }
}

data class DesktopRoutingPolicy(
    val defaultAction: DesktopRoutingAction,
    val rules: List<DesktopRoutingRule>,
    val defaultEngineId: String? = null,
) {
    init {
        require(rules.size <= DesktopRoutingPolicyJson.MAX_ROUTING_RULES) { "Routing policy contains too many rules" }
        require(rules.map(DesktopRoutingRule::id).distinct().size == rules.size) {
            "Routing rule IDs must be unique"
        }
        require(defaultEngineId == null || DesktopRoutingPolicyJson.isRoutingIdentifier(defaultEngineId)) {
            "Default routing engine identifier is invalid"
        }
        require(defaultAction == DesktopRoutingAction.ENGINE || defaultEngineId == null) {
            "Only ENGINE defaults may select an engine"
        }
    }
}

object DesktopRoutingPolicyJson {
    const val SCHEMA_VERSION = 2
    const val MAX_ROUTING_RULES = 256
    const val MAX_JSON_BYTES = 524_288
    const val MAX_RULE_PRIORITY = 100_000
    const val MAX_VALUES_PER_SELECTOR = 128
    private const val MAX_SELECTOR_VALUE_LENGTH = 2_048
    private val WINDOWS_ABSOLUTE_PATH = Regex("(?:[A-Za-z]:[\\\\/]|\\\\\\\\)[^\\u0000-\\u001f\\u007f]{1,2046}")
    private val PROCESS_NAME = Regex("[^/\\\\\\u0000-\\u001f\\u007f]{1,255}")
    private val ROUTING_IDENTIFIER = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")

    fun fromJson(json: String): DesktopRoutingPolicy {
        require(json.toByteArray(Charsets.UTF_8).size <= MAX_JSON_BYTES) {
            "Routing policy JSON exceeds the size limit"
        }
        val root = try {
            JSONObject(json)
        } catch (_: JSONException) {
            throw IllegalArgumentException("Routing policy JSON is invalid")
        }
        val defaultAction = parseAction(root.stringValue("defaultAction"))
        val version = root.intValue("version")
        require(version in 1..SCHEMA_VERSION) { "Routing policy version is unsupported" }
        val groupField = if (version == 1) "rules" else "groups"
        val defaultKeys = setOf("version", "defaultAction", groupField)
        requireExactKeys(
            root,
            if (defaultAction == DesktopRoutingAction.ENGINE && root.has("defaultEngineId")) {
                defaultKeys + "defaultEngineId"
            } else {
                defaultKeys
            },
            "Routing policy",
        )
        val defaultEngineId = if (root.has("defaultEngineId")) root.stringValue("defaultEngineId") else null
        val rulesJson = root.arrayValue(groupField)
        require(rulesJson.length() <= MAX_ROUTING_RULES) { "Routing policy contains too many rules" }
        val rules = (0 until rulesJson.length()).map { index ->
            val rule = rulesJson.objectValue(index)
            val action = parseAction(rule.stringValue("action"))
            val matchMode = if (version == 1) {
                DesktopRoutingMatchMode.ALL
            } else {
                parseMatchMode(rule.stringValue("matchMode"))
            }
            val ruleKeys = setOf(
                "id",
                "priority",
                "enabled",
                "processNames",
                "processPaths",
                "domains",
                "domainSuffixes",
                "ipCidrs",
                "action",
            ) + if (version == 1) emptySet() else setOf("matchMode")
            requireExactKeys(
                rule,
                if (action == DesktopRoutingAction.ENGINE && rule.has("engineId")) ruleKeys + "engineId" else ruleKeys,
                "Routing rule",
            )
            DesktopRoutingRule(
                id = rule.stringValue("id"),
                priority = rule.intValue("priority"),
                enabled = rule.booleanValue("enabled"),
                processNames = rule.stringArray("processNames").map(::validateProcessName),
                processPaths = rule.stringArray("processPaths").map(::validateProcessPath),
                domains = rule.stringArray("domains").map(::normalizeDomain),
                domainSuffixes = rule.stringArray("domainSuffixes").map(::normalizeDomain),
                ipCidrs = rule.stringArray("ipCidrs").map(::normalizeIpCidr),
                action = action,
                engineId = if (rule.has("engineId")) rule.stringValue("engineId") else null,
                matchMode = matchMode,
            )
        }
        return DesktopRoutingPolicy(defaultAction, rules, defaultEngineId)
    }

    fun toJson(policy: DesktopRoutingPolicy): String {
        val json = JSONObject().apply {
            put("version", SCHEMA_VERSION)
            put("defaultAction", policy.defaultAction.name)
            policy.defaultEngineId?.let { put("defaultEngineId", it) }
            put(
                "groups",
                JSONArray().apply {
                    policy.rules.forEach { rule ->
                        put(
                            JSONObject().apply {
                                put("id", rule.id)
                                put("priority", rule.priority)
                                put("enabled", rule.enabled)
                                put("processNames", JSONArray(rule.processNames))
                                put("processPaths", JSONArray(rule.processPaths))
                                put("domains", JSONArray(rule.domains))
                                put("domainSuffixes", JSONArray(rule.domainSuffixes))
                                put("ipCidrs", JSONArray(rule.ipCidrs))
                                put("action", rule.action.name)
                                put("matchMode", rule.matchMode.name)
                                rule.engineId?.let { put("engineId", it) }
                            }
                        )
                    }
                }
            )
        }.toString(2)
        require(json.toByteArray(Charsets.UTF_8).size <= MAX_JSON_BYTES) {
            "Routing policy JSON exceeds the size limit"
        }
        return json
    }

    private fun validateProcessName(value: String): String {
        require(value.length <= MAX_SELECTOR_VALUE_LENGTH && value == value.trim() && PROCESS_NAME.matches(value)) {
            "Process name must be a bounded file name"
        }
        return value
    }

    private fun validateProcessPath(value: String): String {
        require(
            value.length <= MAX_SELECTOR_VALUE_LENGTH &&
                value == value.trim() &&
                (value.startsWith('/') || WINDOWS_ABSOLUTE_PATH.matches(value)) &&
                value.none(Char::isISOControl)
        ) { "Process path must be a bounded absolute path" }
        return value
    }

    internal fun normalizeDomain(value: String): String {
        require(
            value.length <= MAX_SELECTOR_VALUE_LENGTH &&
                value == value.trim() &&
                value.isNotEmpty() &&
                !value.startsWith('.') &&
                !value.endsWith('.')
        ) { "Domain selector is invalid" }
        val ascii = try {
            IDN.toASCII(value, IDN.USE_STD3_ASCII_RULES).lowercase(Locale.ROOT)
        } catch (_: IllegalArgumentException) {
            throw IllegalArgumentException("Domain selector is invalid")
        }
        require(
            ascii.length <= 253 &&
                ascii.split('.').all { label ->
                    label.length in 1..63 && label.first() != '-' && label.last() != '-'
                } &&
                !ascii.contains(':')
        ) { "Domain selector is invalid" }
        require(ascii.toByteArray(Charsets.US_ASCII).all { it.toInt() in 0x21..0x7e }) {
            "Domain selector is invalid"
        }
        require(runCatching { RouteInputs.ip(ascii) }.isFailure) { "Domain selector must not be an IP address" }
        return ascii
    }

    internal fun normalizeIpCidr(value: String): String {
        require(value.length <= 128 && value == value.trim() && value.contains('/')) {
            "IP selector must be a CIDR prefix"
        }
        return try {
            RouteInputs.network(value).prefix
        } catch (_: IllegalArgumentException) {
            throw IllegalArgumentException("IP selector must be a numeric CIDR prefix")
        }
    }

    internal fun isProcessName(value: String): Boolean =
        value.length <= MAX_SELECTOR_VALUE_LENGTH && value == value.trim() && PROCESS_NAME.matches(value)

    internal fun isProcessPath(value: String): Boolean =
        value.length <= MAX_SELECTOR_VALUE_LENGTH &&
            value == value.trim() &&
            (value.startsWith('/') || WINDOWS_ABSOLUTE_PATH.matches(value)) &&
            value.none(Char::isISOControl)

    internal fun parseAction(value: String): DesktopRoutingAction =
        runCatching { DesktopRoutingAction.valueOf(value) }
            .getOrElse { throw IllegalArgumentException("Routing action is unsupported") }

    private fun parseMatchMode(value: String): DesktopRoutingMatchMode =
        runCatching { DesktopRoutingMatchMode.valueOf(value) }
            .getOrElse { throw IllegalArgumentException("Routing group match mode is unsupported") }

    private fun requireExactKeys(value: JSONObject, allowed: Set<String>, description: String) {
        val actual = value.keys().asSequence().toSet()
        require(actual == allowed) { "$description has missing or unsupported fields" }
    }

    internal fun isRoutingIdentifier(value: String): Boolean = ROUTING_IDENTIFIER.matches(value)

    private fun JSONObject.stringValue(key: String): String =
        opt(key) as? String ?: throw IllegalArgumentException("Routing policy field has an invalid type")

    private fun JSONObject.booleanValue(key: String): Boolean =
        opt(key) as? Boolean ?: throw IllegalArgumentException("Routing policy field has an invalid type")

    private fun JSONObject.intValue(key: String): Int {
        val number = opt(key) as? Number
            ?: throw IllegalArgumentException("Routing policy field has an invalid type")
        val value = number.toDouble()
        require(value.isFinite() && value % 1.0 == 0.0 && value in Int.MIN_VALUE.toDouble()..Int.MAX_VALUE.toDouble()) {
            "Routing policy integer field is invalid"
        }
        return value.toInt()
    }

    private fun JSONObject.arrayValue(key: String): JSONArray =
        opt(key) as? JSONArray ?: throw IllegalArgumentException("Routing policy field has an invalid type")

    private fun JSONArray.objectValue(index: Int): JSONObject =
        get(index) as? JSONObject ?: throw IllegalArgumentException("Routing policy rule has an invalid type")

    private fun JSONObject.stringArray(key: String): List<String> {
        val values = arrayValue(key)
        require(values.length() <= MAX_VALUES_PER_SELECTOR) { "Routing selector contains too many values" }
        return (0 until values.length()).map { index ->
            val value = values.get(index) as? String
                ?: throw IllegalArgumentException("Routing selector values must be strings")
            require(value.length <= MAX_SELECTOR_VALUE_LENGTH) { "Routing selector value is too long" }
            value
        }
    }
}

object DesktopRoutingPolicySingboxCompiler {
    const val DEFAULT_DIRECT_OUTBOUND_TAG = "direct"
    const val DEFAULT_BLOCK_OUTBOUND_TAG = "block"
    private val SINGBOX_TAG = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")

    internal fun isValidOutboundTag(value: String): Boolean = SINGBOX_TAG.matches(value)

    fun compile(
        policy: DesktopRoutingPolicy,
        activeEngine: DesktopRoutingEngineOutbound,
        engineOutbounds: Map<String, DesktopRoutingEngineOutbound> = emptyMap(),
        directOutboundTag: String = DEFAULT_DIRECT_OUTBOUND_TAG,
        blockOutboundTag: String = DEFAULT_BLOCK_OUTBOUND_TAG,
        resolveServerTag: String? = null,
    ): JSONArray {
        require(
            SINGBOX_TAG.matches(activeEngine.tag) &&
                SINGBOX_TAG.matches(directOutboundTag) &&
                SINGBOX_TAG.matches(blockOutboundTag)
        ) { "A sing-box outbound tag is invalid" }
        engineOutbounds.forEach { (engineId, outbound) ->
            require(DesktopRoutingPolicyJson.isRoutingIdentifier(engineId) && SINGBOX_TAG.matches(outbound.tag)) {
                "Engine outbound mapping contains an invalid identifier or tag"
            }
        }
        val ordered = policy.rules.withIndex()
            .filter { it.value.enabled }
            .sortedWith(
                compareByDescending<IndexedValue<DesktopRoutingRule>> { it.value.priority }
                    .thenBy { it.index }
            )
        val ruleTargets = ordered.map { indexed ->
            indexed.value.action.target(
                indexed.value.engineId,
                activeEngine,
                engineOutbounds,
                directOutboundTag,
                blockOutboundTag,
            )
        }
        val defaultTarget = policy.defaultAction.target(
            policy.defaultEngineId,
            activeEngine,
            engineOutbounds,
            directOutboundTag,
            blockOutboundTag,
        )
        val hasBridgeTarget = ruleTargets.any { it.isBridge } || defaultTarget.isBridge
        val expandedRuleCount = ordered.sumOf { selectorRules(it.value).size }
        require(expandedRuleCount <= 1_020) {
            "Routing groups expand beyond the Linux policy router rule limit"
        }
        require(resolveServerTag == null || SINGBOX_TAG.matches(resolveServerTag)) {
            "The sing-box resolve server tag is invalid"
        }
        require(!hasBridgeTarget || resolveServerTag != null) {
            "Bridge routing requires an upstream DNS server tag that resolves FakeIP addresses to real records"
        }

        return JSONArray().apply {
            if (hasBridgeTarget) {
                put(JSONObject().put("action", "resolve").put("server", requireNotNull(resolveServerTag)))
            }
            ordered.forEachIndexed { index, indexed ->
                val rule = indexed.value
                selectorRules(rule).forEach { selector ->
                    val compiled = selector
                        .put("action", "route")
                        .put("outbound", ruleTargets[index].tag)
                    if (ruleTargets[index].isBridge) {
                        compiled.put("preferred_by", JSONArray().put(ruleTargets[index].tag))
                    }
                    put(compiled)
                }
            }
            val defaultRule = JSONObject().put("action", "route").put("outbound", defaultTarget.tag)
            if (defaultTarget.isBridge) defaultRule.put("preferred_by", JSONArray().put(defaultTarget.tag))
            put(defaultRule)
        }
    }

    private fun selectorRules(rule: DesktopRoutingRule): List<JSONObject> {
        val predicates = buildList {
            rule.processNames.takeIf { it.isNotEmpty() }?.let { add("process_name" to it) }
            rule.processPaths.takeIf { it.isNotEmpty() }?.let { add("process_path" to it) }
            rule.domains.takeIf { it.isNotEmpty() }?.let { add("domain" to it) }
            rule.domainSuffixes.takeIf {
                it.isNotEmpty()
            }?.let { add("domain_suffix" to it.map { suffix -> ".$suffix" }) }
            rule.ipCidrs.takeIf { it.isNotEmpty() }?.let { add("ip_cidr" to it) }
        }
        return when (rule.matchMode) {
            DesktopRoutingMatchMode.ALL -> listOf(
                JSONObject().apply {
                    predicates.forEach { (field, values) -> put(field, JSONArray(values)) }
                }
            )
            DesktopRoutingMatchMode.ANY -> predicates.map { (field, values) ->
                JSONObject().put(field, JSONArray(values))
            }
        }
    }

    private fun DesktopRoutingAction.target(
        engineId: String?,
        activeEngine: DesktopRoutingEngineOutbound,
        engineOutbounds: Map<String, DesktopRoutingEngineOutbound>,
        directOutboundTag: String,
        blockOutboundTag: String,
    ): DesktopRoutingEngineOutbound = when (this) {
        DesktopRoutingAction.ENGINE -> if (engineId == null) {
            activeEngine
        } else {
            engineOutbounds[engineId]
                ?: throw IllegalArgumentException("No sing-box outbound is mapped for the selected engine")
        }
        DesktopRoutingAction.DIRECT -> DesktopRoutingEngineOutbound(directOutboundTag)
        DesktopRoutingAction.BLOCK -> DesktopRoutingEngineOutbound(blockOutboundTag)
    }
}
