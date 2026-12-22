package ru.ozero.desktop.settings

import ru.ozero.shared.routing.RoutingGroupDraft
import ru.ozero.shared.routingui.RoutingGroupOps

internal typealias DesktopRoutingGroupDraft = RoutingGroupDraft
internal typealias RoutingDraftFailure = ru.ozero.shared.routing.RoutingDraftFailure

/** Adds a running program picked from the desktop process list. */
internal fun DesktopRoutingGroupDraft.withProcess(process: DesktopRunningProcess): DesktopRoutingGroupDraft {
    val names = RoutingGroupOps.lines(processNames)
    return if (process.name in names) this else copy(processNames = (names + process.name).joinToString("\n"))
}

internal fun DesktopRoutingGroupDraft.toggleProcess(process: DesktopRunningProcess): DesktopRoutingGroupDraft =
    if (process.name in selectedProcesses) {
        copy(processNames = (selectedProcesses - process.name).joinToString("\n"))
    } else {
        withProcess(process)
    }
