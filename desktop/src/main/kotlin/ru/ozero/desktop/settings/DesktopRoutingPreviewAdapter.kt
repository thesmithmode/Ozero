package ru.ozero.desktop.settings

import ru.ozero.desktop.vpn.routing.RoutingCheckResult
import ru.ozero.shared.routing.RoutingRulePreview
import ru.ozero.shared.routing.RoutingRulePreviewResult
import ru.ozero.shared.routing.routingRulePreviewMessage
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

/** Keep the process checker and use the shared conservative evaluator for domains. */
internal fun desktopRoutingPreviewMessage(
    config: RoutingConfig,
    value: String,
    checker: DesktopRoutingChecker,
    languageTag: String = "ru",
): String {
    if (DesktopRoutingValueChecker.isProcess(value)) {
        return routingCheckMessage(checker.check(config, value), config, languageTag)
    }
    val result = RoutingRulePreview.check(config, value) { sources, domain ->
        previewRoutingRuleSets(checker, sources, domain)
    }
    return when (result) {
        is RoutingRulePreviewResult.Match ->
            routingCheckMessage(RoutingCheckResult(result.group, result.group.action), config, languageTag)
        is RoutingRulePreviewResult.Default ->
            routingCheckMessage(RoutingCheckResult(null, result.action), config, languageTag)
        else -> routingRulePreviewMessage(result, languageTag)
    }
}
