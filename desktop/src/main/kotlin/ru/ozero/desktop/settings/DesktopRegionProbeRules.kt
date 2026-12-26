package ru.ozero.desktop.settings

import ru.ozero.desktop.engines.singbox.PROBE_HOSTS
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupActionKind
import ru.ozero.shared.routingui.RoutingGroupSources
import ru.ozero.shared.routingui.RoutingModelRules
import ru.ozero.shared.routingui.RoutingRegionSelection

/** An ordinary, user-visible routing group created only after explicit consent. */
internal object DesktopRegionProbeRules {
    private const val GROUP_ID = "desktop-region-probe"
    private val group get() = RoutingGroup(
        id = GROUP_ID,
        name = "Проверка интернета через VPN",
        enabled = true,
        action = RoutingGroupAction.Auto,
        sources = RoutingGroupSources(domains = PROBE_HOSTS),
    )

    enum class Status { NO_REGION, AVAILABLE, ENABLED, CONFLICT, FULL }

    fun status(config: RoutingConfig): Status {
        val regionIndex = regionIndex(config)
        val existing = config.groups.indexOfFirst { it.id == GROUP_ID }
        if (existing >= 0 && (config.groups[existing] != group || existing >= regionIndex)) return Status.CONFLICT
        if (regionIndex < 0) return Status.NO_REGION
        if (existing >= 0) return Status.ENABLED
        return if (config.groups.size >= RoutingModelRules.MAX_GROUPS) Status.FULL else Status.AVAILABLE
    }

    fun change(config: RoutingConfig, enabled: Boolean): RoutingConfig? = when (status(config)) {
        Status.AVAILABLE -> if (enabled) {
            val index = regionIndex(config)
            config.copy(groups = config.groups.toMutableList().apply { add(index, group) })
        } else {
            config
        }
        Status.ENABLED -> if (enabled) config else config.copy(groups = config.groups.filterNot { it.id == GROUP_ID })
        else -> null
    }

    /** Removing a region also removes its untouched opt-in group, as disclosed in the UI. */
    fun afterRegionChange(previous: RoutingConfig, next: RoutingConfig): RoutingConfig =
        if (status(previous) == Status.ENABLED && RoutingRegionSelection.selectedCountry(next) == null) {
            next.copy(groups = next.groups.filterNot { it == group })
        } else {
            next
        }

    private fun regionIndex(config: RoutingConfig): Int {
        val selected = RoutingRegionSelection.selectedCountry(config) ?: return -1
        return config.groups.indexOfFirst {
            it.id == RoutingRegionSelection.GROUP_ID_PREFIX + selected &&
                it.action.kind == RoutingGroupActionKind.DIRECT
        }
    }
}
