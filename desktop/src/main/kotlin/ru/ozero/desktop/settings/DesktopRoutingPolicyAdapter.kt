package ru.ozero.desktop.settings

import ru.ozero.desktop.vpn.routing.DesktopRoutingAction
import ru.ozero.desktop.vpn.routing.DesktopRoutingPolicy
import ru.ozero.desktop.vpn.routing.DesktopRoutingPolicyJson
import ru.ozero.desktop.vpn.routing.DesktopRoutingRule
import ru.ozero.desktop.vpn.routing.DesktopRoutingMatchMode
import ru.ozero.shared.routingui.RoutingPolicyActionKind
import ru.ozero.shared.routingui.RoutingPolicyModel
import ru.ozero.shared.routingui.RoutingPolicyRuleModel
import ru.ozero.shared.routingui.RoutingPolicyTarget

internal object DesktopRoutingPolicyAdapter {
    fun toEditor(policy: DesktopRoutingPolicy): RoutingPolicyModel = RoutingPolicyModel(
        defaultAction = policy.defaultAction.toEditorTarget(policy.defaultEngineId),
        rules = policy.rules.map { rule ->
            RoutingPolicyRuleModel(
                id = rule.id,
                priority = rule.priority,
                enabled = rule.enabled,
                processNames = rule.processNames,
                processPaths = rule.processPaths,
                domains = rule.domains,
                domainSuffixes = rule.domainSuffixes,
                ipCidrs = rule.ipCidrs,
                action = rule.action.toEditorTarget(rule.engineId),
            )
        },
    )

    fun fromEditor(model: RoutingPolicyModel): DesktopRoutingPolicy = DesktopRoutingPolicy(
        defaultAction = model.defaultAction.kind.toDesktopAction(),
        defaultEngineId = model.defaultAction.engineId,
        rules = model.rules.map { rule ->
            DesktopRoutingRule(
                id = rule.id,
                priority = rule.priority,
                enabled = rule.enabled,
                processNames = rule.processNames,
                processPaths = rule.processPaths,
                domains = rule.domains,
                domainSuffixes = rule.domainSuffixes,
                ipCidrs = rule.ipCidrs,
                action = rule.action.kind.toDesktopAction(),
                engineId = rule.action.engineId,
            )
        },
    )

    fun matchModes(policy: DesktopRoutingPolicy): Map<String, DesktopRoutingMatchMode> =
        policy.rules.associate { it.id to it.matchMode }

    fun fromEditor(
        model: RoutingPolicyModel,
        matchModes: Map<String, DesktopRoutingMatchMode>,
    ): DesktopRoutingPolicy = fromEditor(model).let { policy ->
        policy.copy(
            rules = policy.rules.map { rule ->
                val matchMode = matchModes[rule.id] ?: DesktopRoutingMatchMode.ALL
                rule.copy(matchMode = matchMode)
            },
        )
    }

    fun parse(json: String): DesktopRoutingPolicy = DesktopRoutingPolicyJson.fromJson(json)

    private fun DesktopRoutingAction.toEditorTarget(engineId: String?): RoutingPolicyTarget =
        RoutingPolicyTarget(this.toEditorKind(), engineId)

    private fun DesktopRoutingAction.toEditorKind(): RoutingPolicyActionKind = when (this) {
        DesktopRoutingAction.ENGINE -> RoutingPolicyActionKind.ENGINE
        DesktopRoutingAction.DIRECT -> RoutingPolicyActionKind.DIRECT
        DesktopRoutingAction.BLOCK -> RoutingPolicyActionKind.BLOCK
    }

    private fun RoutingPolicyActionKind.toDesktopAction(): DesktopRoutingAction = when (this) {
        RoutingPolicyActionKind.ENGINE -> DesktopRoutingAction.ENGINE
        RoutingPolicyActionKind.DIRECT -> DesktopRoutingAction.DIRECT
        RoutingPolicyActionKind.BLOCK -> DesktopRoutingAction.BLOCK
    }
}
