package ru.ozero.desktop.settings

import ru.ozero.desktop.vpn.routing.DesktopRoutingConfigJson
import ru.ozero.shared.routingui.RoutingDnsMode
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupActionKind
import ru.ozero.shared.routingui.RoutingGroupOps

internal class RoutingDraftFailure(message: String) : IllegalArgumentException(message)

/** Editable text form of a routing group; one value per line in every list field. */
internal data class DesktopRoutingGroupDraft(
    val original: RoutingGroup,
    val name: String = original.name,
    val actionKind: RoutingGroupActionKind = original.action.kind,
    val engineId: String? = original.action.engineId,
    val dnsMode: RoutingDnsMode = original.dnsMode,
    val ruleSets: Set<String> = original.sources.ruleSets.toSet(),
    val domains: String = original.sources.domains.joinToString("\n"),
    val domainSuffixes: String = original.sources.domainSuffixes.joinToString("\n"),
    val domainKeywords: String = original.sources.domainKeywords.joinToString("\n"),
    val domainRegexes: String = original.sources.domainRegexes.joinToString("\n"),
    val ipCidrs: String = original.sources.ipCidrs.joinToString("\n"),
    val ports: String = (original.sources.ports.map(Int::toString) + original.sources.portRanges).joinToString("\n"),
    val processNames: String = original.sources.processNames.joinToString("\n"),
    val processPaths: String = original.sources.processPaths.joinToString("\n"),
    val userIds: String = original.sources.userIds.joinToString("\n"),
) {
    /** Adds a running program picked from the process list (file name and full path). */
    fun withProcess(process: DesktopRunningProcess): DesktopRoutingGroupDraft = copy(
        processNames = appendLine(processNames, process.name),
    )

    val selectedProcesses: List<String> get() = RoutingGroupOps.lines(processNames)

    fun toggleProcess(process: DesktopRunningProcess): DesktopRoutingGroupDraft =
        if (process.name in selectedProcesses) {
            copy(processNames = (selectedProcesses - process.name).joinToString("\n"))
        } else {
            withProcess(process)
        }

    fun toggleRuleSet(id: String): DesktopRoutingGroupDraft =
        copy(ruleSets = if (id in ruleSets) ruleSets - id else ruleSets + id)

    /** Builds the group; throws [IllegalArgumentException] with a Russian message identifying the field. */
    fun toGroup(): RoutingGroup {
        val trimmedName = validatedName()
        val action = routingAction()
        val portLines = RoutingGroupOps.lines(ports)
        val singlePorts = parseSinglePorts(portLines)
        val sources = original.sources.copy(
            ruleSets =
            original.sources.ruleSets.filter { it in ruleSets } +
                (ruleSets - original.sources.ruleSets.toSet()).sorted(),
            domains = canonical(domains, "домен", DesktopRoutingConfigJson::canonicalDomain),
            domainSuffixes = canonical(
                domainSuffixes,
                "суффикс домена",
                DesktopRoutingConfigJson::canonicalDomain,
            ),
            domainKeywords = RoutingGroupOps.lines(domainKeywords).distinct(),
            domainRegexes = RoutingGroupOps.lines(domainRegexes).distinct(),
            ipCidrs = canonical(
                ipCidrs,
                "IP-адрес или подсеть",
                DesktopRoutingConfigJson::canonicalCidr,
            ),
            ports = singlePorts.distinct(),
            portRanges = portLines.filter { ':' in it }.distinct(),
            processNames = RoutingGroupOps.lines(processNames).distinct(),
            processPaths = RoutingGroupOps.lines(processPaths).distinct(),
            userIds = parseUserIds(),
        )
        val group = RoutingGroup(
            id = original.id,
            name = trimmedName,
            // A group that was empty becomes active once it has sources; others keep their switch.
            enabled = !sources.isEmpty() && (original.enabled || original.sources.isEmpty()),
            action = action,
            sources = sources,
            dnsMode = dnsMode,
            matchAll = original.matchAll,
        )
        DesktopRoutingConfigJson.validateGroup(group)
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

    private fun appendLine(text: String, value: String): String {
        val lines = RoutingGroupOps.lines(text)
        return if (value in lines) text else (lines + value).joinToString("\n")
    }
}
