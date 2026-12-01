package ru.ozero.shared.routingui

enum class RoutingPolicyActionKind {
    ENGINE,
    DIRECT,
    BLOCK,
}

data class RoutingPolicyTarget(
    val kind: RoutingPolicyActionKind = RoutingPolicyActionKind.ENGINE,
    val engineId: String? = null,
) {
    init {
        require(kind == RoutingPolicyActionKind.ENGINE || engineId == null)
        require(engineId == null || engineId.isNotBlank())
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
)

data class RoutingPolicyModel(
    val defaultAction: RoutingPolicyTarget = RoutingPolicyTarget(),
    val rules: List<RoutingPolicyRuleModel> = emptyList(),
)

data class RoutingEngineOption(
    val id: String?,
    val label: String,
)
