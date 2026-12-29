package ru.ozero.shared.routing

import ru.ozero.shared.routingui.RoutingDnsMode
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupActionKind

/** Describes the requested DNS preference before the compiler applies its safety checks. */
fun routingDnsPreferenceLabel(
    mode: RoutingDnsMode,
    action: RoutingGroupActionKind,
    directAllowed: Boolean,
    languageTag: String = "ru",
): String {
    val direct = mode == RoutingDnsMode.DIRECT ||
        (mode == RoutingDnsMode.AUTO && action == RoutingGroupActionKind.DIRECT)
    val key = when {
        direct && !directAllowed -> "dns_restricted"
        mode == RoutingDnsMode.AUTO && direct -> "dns_auto_direct"
        mode == RoutingDnsMode.AUTO -> "dns_auto_tunnel"
        direct -> "dns_direct"
        else -> "dns_tunnel"
    }
    return routingEditorText(key, languageTag)
}

/** Counts selector values consistently in the Android and desktop group lists. */
fun routingGroupSourceSummary(
    group: RoutingGroup,
    label: (String) -> String = ::russianRoutingSourceLabel,
): String {
    val sources = group.sources
    val parts = buildList {
        fun addCount(key: String, count: Int) {
            if (count > 0) add("${label(key)}: $count")
        }
        addCount("sets", sources.ruleSets.size + sources.remoteRuleSets.size)
        addCount(
            "domains",
            sources.domains.size + sources.domainSuffixes.size +
                sources.domainKeywords.size + sources.domainRegexes.size,
        )
        addCount("subnets", sources.ipCidrs.size)
        addCount("ports", sources.ports.size + sources.portRanges.size)
        addCount("processes", sources.processNames.size + sources.processPaths.size)
        addCount("uids", sources.userIds.size)
        addCount("protocols", sources.networks.size + sources.protocols.size)
    }
    return parts.joinToString(", ").ifEmpty { label("empty_source") }
}

private fun russianRoutingSourceLabel(key: String): String = when (key) {
    "sets" -> "списков"
    "domains" -> "доменов"
    "subnets" -> "подсетей"
    "ports" -> "портов"
    "processes" -> "процессов"
    "uids" -> "UID"
    "protocols" -> "протоколов"
    "empty_source" -> "пусто"
    else -> key
}
