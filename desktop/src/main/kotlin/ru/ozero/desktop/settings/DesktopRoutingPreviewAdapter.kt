package ru.ozero.desktop.settings

import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources

/** Reuse the desktop local SRS matcher without evaluating unrelated selectors. */
internal fun previewRoutingRuleSets(
    checker: DesktopRoutingChecker,
    sources: RoutingGroupSources,
    domain: String,
): Boolean? {
    if (DesktopRoutingValueChecker.isProcess(domain)) return null
    val group = RoutingGroup("preview", "Проверка", true, RoutingGroupAction.Auto, sources)
    val result = checker.check(RoutingConfig(groups = listOf(group), privateDirect = false), domain)
    return when {
        result.group != null -> true
        result.missingRuleSets.isNotEmpty() -> null
        else -> false
    }
}
