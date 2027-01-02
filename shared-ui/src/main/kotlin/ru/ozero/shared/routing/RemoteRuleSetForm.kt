package ru.ozero.shared.routing

import ru.ozero.shared.routingui.RuleSetKind

internal data class RemoteRuleSetForm(
    val previousId: String? = null,
    val id: String = "",
    val url: String = "",
    val kind: RuleSetKind = RuleSetKind.DOMAIN,
)
