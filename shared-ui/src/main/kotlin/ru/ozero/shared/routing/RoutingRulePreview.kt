package ru.ozero.shared.routing

import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources
import ru.ozero.shared.routingui.RuleSetCatalog
import ru.ozero.shared.routingui.RuleSetKind

sealed interface RoutingRulePreviewResult {
    data object InvalidDomain : RoutingRulePreviewResult

    data class Match(val group: RoutingGroup, val priority: Int) : RoutingRulePreviewResult

    data class Default(val action: RoutingGroupAction) : RoutingRulePreviewResult

    data class Uncertain(
        val group: RoutingGroup?,
        val priority: Int?,
        val reasons: List<String>,
        val fallback: RoutingGroupAction? = null,
    ) : RoutingRulePreviewResult
}

/**
 * Local, conservative preview of the shared sing-box group order. Karing's domain probe also
 * cannot establish a connection's context. See https://karing.app/app-manual/diversion and
 * https://sing-box.sagernet.org/configuration/route/rule/ for the underlying rule semantics.
 */
object RoutingRulePreview {
    private enum class Verdict { YES, NO, UNKNOWN }

    fun check(
        config: RoutingConfig,
        input: String,
        matchRuleSets: ((RoutingGroupSources, String) -> Boolean?)? = null,
    ): RoutingRulePreviewResult {
        val domain = RoutingConfigCodec.canonicalDomain(input) ?: return RoutingRulePreviewResult.InvalidDomain
        config.groups.forEachIndexed { index, group ->
            if (!group.enabled) return@forEachIndexed
            val conditions = conditions(group.sources, domain, matchRuleSets)
            val verdict = if (group.matchAll) {
                when {
                    conditions.any { it.second == Verdict.NO } -> Verdict.NO
                    conditions.any { it.second == Verdict.UNKNOWN } -> Verdict.UNKNOWN
                    else -> Verdict.YES
                }
            } else {
                when {
                    conditions.any { it.second == Verdict.YES } -> Verdict.YES
                    conditions.any { it.second == Verdict.UNKNOWN } -> Verdict.UNKNOWN
                    else -> Verdict.NO
                }
            }
            when (verdict) {
                Verdict.YES -> return RoutingRulePreviewResult.Match(group, index + 1)
                Verdict.NO -> Unit
                Verdict.UNKNOWN -> return RoutingRulePreviewResult.Uncertain(
                    group,
                    index + 1,
                    conditions.filter { it.second == Verdict.UNKNOWN }.map { it.first },
                )
            }
        }
        if (config.privateDirect) {
            return RoutingRulePreviewResult.Uncertain(
                null, null, listOf("адрес назначения и доступ к локальной сети"),
                config.finalAction,
            )
        }
        return RoutingRulePreviewResult.Default(config.finalAction)
    }

    private fun conditions(
        sources: RoutingGroupSources,
        domain: String,
        matchRuleSets: ((RoutingGroupSources, String) -> Boolean?)?,
    ): List<Pair<String, Verdict>> = buildList {
        addRuleSetCondition(sources, domain, matchRuleSets)
        addDomainConditions(sources, domain)
        addContextConditions(sources)
    }

    private fun MutableList<Pair<String, Verdict>>.addRuleSetCondition(
        sources: RoutingGroupSources,
        domain: String,
        matchRuleSets: ((RoutingGroupSources, String) -> Boolean?)?,
    ) {
        val domainSets = sources.ruleSets.filter { RuleSetCatalog.find(it)?.kind == RuleSetKind.DOMAIN }
        val remoteDomains = sources.remoteRuleSets.filter { it.kind == RuleSetKind.DOMAIN }
        if (sources.ruleSets.isNotEmpty() || sources.remoteRuleSets.isNotEmpty()) {
            val domainResult = if (domainSets.isEmpty() && remoteDomains.isEmpty()) {
                false
            } else {
                runCatching {
                    matchRuleSets?.invoke(
                        RoutingGroupSources(ruleSets = domainSets, remoteRuleSets = remoteDomains),
                        domain,
                    )
                }.getOrNull()
            }
            val hasIpSets = domainSets.size != sources.ruleSets.size ||
                remoteDomains.size != sources.remoteRuleSets.size
            add(
                "списки GeoSite/GeoIP или SRS" to when {
                    domainResult == true -> Verdict.YES
                    domainResult == null || hasIpSets -> Verdict.UNKNOWN
                    else -> Verdict.NO
                },
            )
        }
    }

    private fun MutableList<Pair<String, Verdict>>.addDomainConditions(sources: RoutingGroupSources, domain: String) {
        if (sources.domains.isNotEmpty()) add("домен" to verdict(domain in sources.domains))
        if (sources.domainSuffixes.isNotEmpty()) {
            add("суффикс" to verdict(sources.domainSuffixes.any { domain == it || domain.endsWith(".$it") }))
        }
        if (sources.domainKeywords.isNotEmpty()) {
            add("ключевое слово" to verdict(sources.domainKeywords.any { it in domain }))
        }
        if (sources.domainRegexes.isNotEmpty()) add("регулярное выражение" to Verdict.UNKNOWN)
    }

    private fun MutableList<Pair<String, Verdict>>.addContextConditions(sources: RoutingGroupSources) {
        if (sources.ipCidrs.isNotEmpty()) add("IP-адрес" to Verdict.UNKNOWN)
        if (sources.ports.isNotEmpty() || sources.portRanges.isNotEmpty()) add("порт" to Verdict.UNKNOWN)
        if (sources.networks.isNotEmpty()) add("сеть TCP/UDP" to Verdict.UNKNOWN)
        if (sources.protocols.isNotEmpty()) add("протокол" to Verdict.UNKNOWN)
        if (sources.processNames.isNotEmpty() || sources.processPaths.isNotEmpty()) add("приложение" to Verdict.UNKNOWN)
        if (sources.userIds.isNotEmpty()) add("пользователь" to Verdict.UNKNOWN)
    }

    private fun verdict(matches: Boolean): Verdict = if (matches) Verdict.YES else Verdict.NO
}
