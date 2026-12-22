package ru.ozero.shared.routing

import ru.ozero.shared.routingui.RemoteRuleSet
import ru.ozero.shared.routingui.RoutingDnsMode
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupActionKind
import ru.ozero.shared.routingui.RoutingGroupOps
import ru.ozero.shared.routingui.RoutingNetwork
import ru.ozero.shared.routingui.RoutingModelRules
import ru.ozero.shared.routingui.RuleSetKind
import java.net.URI

class RoutingDraftFailure(message: String) : IllegalArgumentException(message)

/** Editable text form of a routing group; one value per line in every list field. */
data class RoutingGroupDraft(
    val original: RoutingGroup,
    val name: String = original.name,
    val actionKind: RoutingGroupActionKind = original.action.kind,
    val engineId: String? = original.action.engineId,
    val dnsMode: RoutingDnsMode = original.dnsMode,
    val matchAll: Boolean = original.matchAll,
    val ruleSets: Set<String> = original.sources.ruleSets.toSet(),
    val remoteRuleSets: List<RemoteRuleSet> = original.sources.remoteRuleSets,
    val remoteRuleSetIds: Set<String> = original.sources.remoteRuleSets.map { it.id }.toSet(),
    val domains: String = original.sources.domains.joinToString("\n"),
    val domainSuffixes: String = original.sources.domainSuffixes.joinToString("\n"),
    val domainKeywords: String = original.sources.domainKeywords.joinToString("\n"),
    val domainRegexes: String = original.sources.domainRegexes.joinToString("\n"),
    val ipCidrs: String = original.sources.ipCidrs.joinToString("\n"),
    val ports: String = (original.sources.ports.map(Int::toString) + original.sources.portRanges).joinToString("\n"),
    val processNames: String = original.sources.processNames.joinToString("\n"),
    val processPaths: String = original.sources.processPaths.joinToString("\n"),
    val userIds: String = original.sources.userIds.joinToString("\n"),
    val networks: Set<RoutingNetwork> = original.sources.networks.toSet(),
    val protocols: Set<String> = original.sources.protocols.toSet(),
) {
    val selectedProcesses: List<String> get() = RoutingGroupOps.lines(processNames)

    fun toggleRuleSet(id: String): RoutingGroupDraft =
        copy(ruleSets = if (id in ruleSets) ruleSets - id else ruleSets + id)

    fun saveRemoteRuleSet(previousId: String?, id: String, url: String, kind: RuleSetKind): RoutingGroupDraft {
        val cleanId = id.trim()
        val cleanUrl = url.trim()
        validateRemoteAddress(cleanId, cleanUrl)
        val index = validateRemotePosition(previousId, cleanId)
        val entry = RemoteRuleSet(cleanId, cleanUrl, kind)
        val entries = remoteRuleSets.toMutableList()
        if (index < 0) entries.add(entry) else entries[index] = entry
        val selected = if (previousId == null || previousId in remoteRuleSetIds) {
            (remoteRuleSetIds - setOfNotNull(previousId)) + cleanId
        } else {
            remoteRuleSetIds
        }
        return copy(remoteRuleSets = entries, remoteRuleSetIds = selected)
    }

    private fun validateRemoteAddress(cleanId: String, cleanUrl: String) {
        if (!RoutingModelRules.isIdentifier(cleanId)) {
            throw RoutingDraftFailure(
                "ID должен содержать до 128 букв латиницы, цифр, точек, дефисов или подчёркиваний.",
            )
        }
        if (!isSafeRuleSetUrl(cleanUrl)) {
            throw RoutingDraftFailure("Укажите HTTPS URL без учётных данных и фрагмента.")
        }
    }

    private fun validateRemotePosition(previousId: String?, cleanId: String): Int {
        val index = remoteRuleSets.indexOfFirst { it.id == previousId }
        if (previousId != null && index < 0) throw RoutingDraftFailure("Список правил больше не существует.")
        if (remoteRuleSets.any { it.id == cleanId && it.id != previousId }) {
            throw RoutingDraftFailure("Список с таким ID уже существует.")
        }
        if (previousId == null && remoteRuleSets.size >= RoutingModelRules.MAX_VALUES) {
            throw RoutingDraftFailure("Достигнут предел числа списков правил.")
        }
        return index
    }

    fun removeRemoteRuleSet(id: String): RoutingGroupDraft = copy(
        remoteRuleSets = remoteRuleSets.filterNot { it.id == id },
        remoteRuleSetIds = remoteRuleSetIds - id,
    )

    fun toggleRemoteRuleSet(id: String): RoutingGroupDraft {
        if (remoteRuleSets.none { it.id == id }) return this
        return copy(remoteRuleSetIds = if (id in remoteRuleSetIds) remoteRuleSetIds - id else remoteRuleSetIds + id)
    }

    private fun isSafeRuleSetUrl(value: String): Boolean {
        if (!RoutingModelRules.isHttpsUrl(value)) return false
        val uri = try {
            URI(value)
        } catch (_: java.net.URISyntaxException) {
            return false
        }
        return uri.host != null &&
            uri.rawUserInfo == null &&
            uri.rawFragment == null &&
            (uri.port == -1 || uri.port in 1..65535)
    }

    /** Builds the group; throws [IllegalArgumentException] with a Russian message identifying the field. */
    fun toGroup(): RoutingGroup {
        val trimmedName = validatedName()
        val action = routingAction()
        val portLines = RoutingGroupOps.lines(ports)
        val singlePorts = parseSinglePorts(portLines)
        val sources = original.sources.copy(
            ruleSets = original.sources.ruleSets.filter { it in ruleSets } +
                (ruleSets - original.sources.ruleSets.toSet()).sorted(),
            remoteRuleSets = remoteRuleSets.filter { it.id in remoteRuleSetIds },
            domains = canonical(domains, "домен", RoutingConfigCodec::canonicalDomain),
            domainSuffixes = canonical(
                domainSuffixes,
                "суффикс домена",
                RoutingConfigCodec::canonicalDomain,
            ),
            domainKeywords = RoutingGroupOps.lines(domainKeywords).distinct(),
            domainRegexes = RoutingGroupOps.lines(domainRegexes).distinct(),
            ipCidrs = canonical(
                ipCidrs,
                "IP-адрес или подсеть",
                RoutingConfigCodec::canonicalCidr,
            ),
            ports = singlePorts.distinct(),
            portRanges = portLines.filter { ':' in it }.distinct(),
            processNames = RoutingGroupOps.lines(processNames).distinct(),
            processPaths = RoutingGroupOps.lines(processPaths).distinct(),
            userIds = parseUserIds(),
            networks = original.sources.networks.filter { it in networks } +
                RoutingNetwork.values().filter { it in networks && it !in original.sources.networks },
            protocols = original.sources.protocols.filter { it in protocols } +
                RoutingModelRules.PROTOCOLS.filter { it in protocols && it !in original.sources.protocols },
        )
        val group = RoutingGroup(
            id = original.id,
            name = trimmedName,
            // A group that was empty becomes active once it has sources; others keep their switch.
            enabled = !sources.isEmpty() && (original.enabled || original.sources.isEmpty()),
            action = action,
            sources = sources,
            dnsMode = dnsMode,
            matchAll = matchAll,
        )
        RoutingConfigCodec.validateGroup(group)
        return group
    }

    private fun validatedName(): String = name.trim().ifEmpty {
        throw RoutingDraftFailure("Введите название группы.")
    }

    private fun routingAction(): RoutingGroupAction = when (actionKind) {
        RoutingGroupActionKind.ENGINE -> RoutingGroupAction.engine(
            engineId ?: throw RoutingDraftFailure("Выберите движок."),
        )
        RoutingGroupActionKind.AUTO -> RoutingGroupAction.Auto
        RoutingGroupActionKind.DIRECT -> RoutingGroupAction.Direct
        RoutingGroupActionKind.BLOCK -> RoutingGroupAction.Block
    }

    private fun parseSinglePorts(lines: List<String>): List<Int> =
        lines.filter { ':' !in it }.map { line ->
            line.toIntOrNull()?.takeIf { it in 1..65535 }
                ?: throw RoutingDraftFailure("Проверьте порт. Допустимы значения от 1 до 65535.")
        }

    private fun parseUserIds(): List<Int> =
        RoutingGroupOps.lines(userIds).map { line ->
            line.toIntOrNull()?.takeIf { it >= 0 }
                ?: throw RoutingDraftFailure("Проверьте UID пользователя.")
        }.distinct()

    private fun canonical(text: String, what: String, normalize: (String) -> String?): List<String> =
        RoutingGroupOps.lines(text).map {
            normalize(it) ?: throw RoutingDraftFailure("Проверьте поле «$what».")
        }.distinct()
}
