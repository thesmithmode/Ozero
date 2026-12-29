package ru.ozero.desktop.engines.singbox

import org.json.JSONArray
import java.security.MessageDigest
import ru.ozero.desktop.vpn.routing.RoutePlan
import ru.ozero.desktop.vpn.routing.isMarkedStandaloneByeDpi

internal fun normalizeTargets(
    activeTarget: DesktopPolicyTunOutboundTarget,
    availableTargets: List<DesktopPolicyTunOutboundTarget>,
): List<DesktopPolicyTunOutboundTarget> {
    require(availableTargets.size in 1..16) { "Policy TUN supports one to sixteen live engine targets." }
    require(availableTargets.count { it.engineId == activeTarget.engineId } == 1) {
        "The active policy engine must be included among live targets."
    }
    require(
        availableTargets.map(DesktopPolicyTunOutboundTarget::engineId).distinct().size == availableTargets.size
    ) {
        "Live policy engine identifiers must be unique."
    }
    val targets = listOf(activeTarget) + availableTargets.filterNot { it.engineId == activeTarget.engineId }
    val bridges = targets.filter(DesktopPolicyTunOutboundTarget::isBridge)
    val grouped = bridges.filter { it.policyGroupId != null }
    require(targets.none { ru.ozero.enginescore.settings.LegacyEngineMigration.isRemoved(it.engineId) }) {
        "A retired engine cannot be used as a policy target."
    }
    require(targets.none { !it.isBridge && it.policyGroupId != null }) {
        "Only native Bridge targets may carry policy group ownership."
    }
    if (grouped.isEmpty()) {
        require(bridges.count { it.parentHelperLeaseId != null } <= 1) {
            "Linux policy TUN supports one helper-owned egress target at a time."
        }
        require(!isLinuxHost() || bridges.size <= 1) {
            "Linux supports one helper-owned bridge egress target at a time."
        }
    } else {
        require(
            isLinuxHost() &&
                grouped.size == bridges.size &&
                grouped.size <= RoutePlan.SINGBOX_BRIDGE_TABLE_INDEX_COUNT &&
                grouped.map { it.policyGroupId }.distinct().size == 1 &&
                grouped.all { it.parentHelperLeaseId != null } &&
                grouped.map { it.parentHelperLeaseId }.distinct().size == grouped.size &&
                grouped.map { it.interfaceName }.distinct().size == grouped.size &&
                targets.none { !it.isBridge && it.policyGroupId == null && it.parentHelperLeaseId != null }
        ) {
            "Linux native egress targets must belong to the same bounded policy group."
        }
    }
    return targets
}

internal fun targetTag(engineId: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(engineId.toByteArray(Charsets.UTF_8))
    return "ozero-engine-" + digest.take(12).joinToString("") { "%02x".format(it) }
}

private fun isLinuxHost(): Boolean = System.getProperty("os.name").startsWith("Linux", ignoreCase = true)

internal fun requirePolicyTargetUpstreams(target: DesktopPolicyTunOutboundTarget) {
    if (target.engineId == "byedpi") {
        require(
            !target.isBridge &&
                target.upstreamHosts.isEmpty() &&
                isMarkedStandaloneByeDpi(target.engineId, target.linuxByeDpiLeaseId)
        ) {
            "Standalone ByeDPI policy target requires its exact marked Linux process lease."
        }
    } else {
        require(target.upstreamHosts.isNotEmpty()) {
            "Each live desktop engine must declare upstream bypass endpoints."
        }
    }
}

internal fun targetOutbounds(
    targets: List<DesktopPolicyTunOutboundTarget>,
    tagsByEngineId: Map<String, String>,
): JSONArray {
    val outbounds = JSONArray()
    var bridgeIndex = 0
    targets.forEach { target ->
        val outbound = target.outboundJson().put("tag", tagsByEngineId.getValue(target.engineId))
        require(outbound.optString("type") == if (target.isBridge) "bridge" else "socks") {
            "The selected engine target has an incompatible sing-box outbound type."
        }
        if (target.isBridge) {
            outbound.put("iproute2_table_index", SingboxPolicyTunConfig.BRIDGE_TABLE_INDEX_BASE + bridgeIndex)
            outbound.put("iproute2_rule_index", SingboxPolicyTunConfig.BRIDGE_RULE_INDEX_BASE + bridgeIndex * 2)
            bridgeIndex++
        }
        outbounds.put(outbound)
    }
    return outbounds
}
