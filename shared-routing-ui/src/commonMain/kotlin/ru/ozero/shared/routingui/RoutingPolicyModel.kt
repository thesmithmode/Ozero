package ru.ozero.shared.routingui

enum class RoutingPolicyActionKind {
    ENGINE,
    DIRECT,
    BLOCK,
}

object RoutingPolicyModelLimits {
    const val MAX_RULES = 256
    const val MAX_RULE_PRIORITY = 100_000
    const val MAX_VALUES_PER_SELECTOR = 128
    const val MAX_SELECTOR_VALUE_LENGTH = 2_048
}

data class RoutingPolicyTarget(
    val kind: RoutingPolicyActionKind = RoutingPolicyActionKind.ENGINE,
    val engineId: String? = null,
) {
    init {
        require(kind == RoutingPolicyActionKind.ENGINE || engineId == null)
        require(engineId == null || ROUTING_IDENTIFIER.matches(engineId))
    }
}

data class RoutingPolicyRuleModel(
    val id: String,
    val priority: Int,
    val enabled: Boolean = true,
    val processNames: List<String> = emptyList(),
    val processPaths: List<String> = emptyList(),
    val domains: List<String> = emptyList(),
    val domainSuffixes: List<String> = emptyList(),
    val ipCidrs: List<String> = emptyList(),
    val action: RoutingPolicyTarget = RoutingPolicyTarget(),
) {
    init {
        require(ROUTING_IDENTIFIER.matches(id))
        require(priority in 0..RoutingPolicyModelLimits.MAX_RULE_PRIORITY)
        val selectors = listOf(processNames, processPaths, domains, domainSuffixes, ipCidrs)
        require(selectors.all { RoutingPolicyEditorEvents.isValidSelectorValues(it) })
    }

    fun hasSelectors(): Boolean =
        processNames.isNotEmpty() ||
            processPaths.isNotEmpty() ||
            domains.isNotEmpty() ||
            domainSuffixes.isNotEmpty() ||
            ipCidrs.isNotEmpty()
}

data class RoutingPolicyModel(
    val defaultAction: RoutingPolicyTarget = RoutingPolicyTarget(),
    val rules: List<RoutingPolicyRuleModel> = emptyList(),
) {
    init {
        require(rules.size <= RoutingPolicyModelLimits.MAX_RULES)
        require(rules.map(RoutingPolicyRuleModel::id).distinct().size == rules.size)
        require(rules.all(RoutingPolicyRuleModel::hasSelectors))
    }
}

object RoutingPolicyEditorEvents {
    fun normalizeSelectorLines(text: String, normalizeValue: (String) -> String = { it }): List<String> =
        text.split('\n')
            .map { normalizeValue(it.trim()) }
            .filter { it.isNotEmpty() }
            .distinct()

    fun normalizeDomainSelector(value: String, suffix: Boolean = false): String {
        var normalized = value.trim().lowercase()
        if (suffix) normalized = normalized.removePrefix(".")
        if (normalized.endsWith('.')) normalized = normalized.dropLast(1)
        return normalized
    }

    fun parsePriority(text: String): Int? =
        text.toIntOrNull()?.takeIf { it in 0..RoutingPolicyModelLimits.MAX_RULE_PRIORITY }

    fun rulesForDisplay(policy: RoutingPolicyModel): List<RoutingPolicyRuleModel> =
        policy.rules.withIndex()
            .sortedWith(
                compareByDescending<IndexedValue<RoutingPolicyRuleModel>> { it.value.priority }
                    .thenBy { it.index },
            )
            .map { it.value }

    fun isValidSelectorValues(values: List<String>): Boolean =
        values.size <= RoutingPolicyModelLimits.MAX_VALUES_PER_SELECTOR &&
            values.all {
                it.isNotBlank() && it == it.trim() && it.length <= RoutingPolicyModelLimits.MAX_SELECTOR_VALUE_LENGTH
            } &&
            values.distinct().size == values.size

    fun addRule(policy: RoutingPolicyModel, id: String): RoutingPolicyModel {
        val priority = ((policy.rules.maxOfOrNull { it.priority } ?: 0) + 1)
            .coerceAtMost(RoutingPolicyModelLimits.MAX_RULE_PRIORITY)
        val rule = RoutingPolicyRuleModel(
            id = id,
            priority = priority,
            enabled = false,
            processNames = listOf("ozero-new-rule"),
        )
        return policy.copy(rules = policy.rules + rule)
    }

    fun updateRule(policy: RoutingPolicyModel, updated: RoutingPolicyRuleModel): RoutingPolicyModel {
        require(updated.hasSelectors())
        require(policy.rules.any { it.id == updated.id })
        return policy.copy(rules = policy.rules.map { if (it.id == updated.id) updated else it })
    }

    fun removeRule(policy: RoutingPolicyModel, id: String): RoutingPolicyModel =
        policy.copy(rules = policy.rules.filterNot { it.id == id })
}

data class RoutingEngineOption(
    val id: String?,
    val label: String,
)

private val ROUTING_IDENTIFIER = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")
