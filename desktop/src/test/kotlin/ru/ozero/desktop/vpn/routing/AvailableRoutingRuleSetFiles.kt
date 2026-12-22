package ru.ozero.desktop.vpn.routing

import ru.ozero.shared.routingui.RemoteRuleSet
import ru.ozero.shared.routingui.RuleSetEntry

/** Paths for structural config tests. Native tests compile real rule-set files instead. */
internal object AvailableRoutingRuleSetFiles : RoutingRuleSetFiles {
    override fun catalogPath(entry: RuleSetEntry): String = "/ozero/rulesets/${entry.fileName}"
    override fun remotePath(remote: RemoteRuleSet): String = "/ozero/rulesets/remote-${remote.id}.srs"
}
