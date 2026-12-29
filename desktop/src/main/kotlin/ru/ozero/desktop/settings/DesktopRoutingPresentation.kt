package ru.ozero.desktop.settings

import ru.ozero.app.ui.settings.engines.SINGBOX_BYEDPI_CHAIN_LABEL
import ru.ozero.desktop.vpn.routing.RoutingCheckResult
import ru.ozero.shared.routing.routingEditorText
import ru.ozero.shared.routing.routingGroupSourceSummary
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupActionKind

internal fun routingActionLabel(action: RoutingGroupAction, languageTag: String = "ru"): String {
    fun label(key: String) = DesktopStrings.get("desktop_route_$key", languageTag)
    if (removedDesktopEngine(action.engineId)) return DesktopStrings.get("desktop_tray_unavailable", languageTag)
    return when (action.kind) {
        RoutingGroupActionKind.AUTO -> routingEditorText("policy_auto", languageTag)
        RoutingGroupActionKind.ENGINE -> "${label("engine")} ${desktopEngineLabel(action.engineId.orEmpty())}"
        RoutingGroupActionKind.DIRECT -> routingEditorText("policy_direct", languageTag)
        RoutingGroupActionKind.BLOCK -> routingEditorText("policy_block", languageTag)
    }
}

internal fun desktopEngineLabel(id: String): String = when (id) {
    "singbox" -> "Sing-box"
    "opera" -> "Opera"
    "masque" -> "WARP (MASQUE)"
    "warp" -> "WARP"
    "fptn" -> "FPTN"
    "urnetwork" -> "URnetwork"
    "byedpi" -> "ByeDPI"
    "byedpi-singbox" -> SINGBOX_BYEDPI_CHAIN_LABEL
    else -> id
}

internal fun routingCheckMessage(
    result: RoutingCheckResult,
    config: RoutingConfig? = null,
    languageTag: String = "ru",
): String {
    fun text(key: String) = routingEditorText(key, languageTag)
    result.uncertainGroup?.let { group ->
        val index = config?.groups?.indexOfFirst { it.id == group.id } ?: -1
        val label = if (index >= 0) {
            text("preview_group").replace("{priority}", (index + 1).toString()).replace("{group}", group.name)
        } else {
            text("check_match").substringBefore(" → ").replace("{group}", group.name) + "."
        }
        return "$label ${text("check_uncertain")}"
    }
    val target = routingActionLabel(result.action, languageTag)
    val head =
        result.group?.let { text("check_match").replace("{group}", it.name).replace("{action}", target) }
            ?: text("check_default").replace("{action}", target)
    val missing = result.missingRuleSets.takeIf { it.isNotEmpty() }
        ?.let { "\n" + text("check_missing").replace("{lists}", it.joinToString(", ")) }
    val priority = result.group?.let { matched -> config?.groups?.indexOfFirst { it.id == matched.id } }
    val detail = if (priority != null && priority >= 0) {
        "\n" + text("check_priority").replace("{priority}", (priority + 1).toString())
    } else {
        ""
    }
    return head + detail + missing.orEmpty()
}

internal fun routingGroupSummary(group: RoutingGroup, languageTag: String = "ru"): String {
    val sources = routingGroupSourceSummary(group) { key ->
        if (key == "uids") "UID" else routingEditorText("source_$key", languageTag)
    }
    return "${routingActionLabel(group.action, languageTag)} · $sources"
}
