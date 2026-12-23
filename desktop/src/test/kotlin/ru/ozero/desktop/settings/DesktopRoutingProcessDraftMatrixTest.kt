package ru.ozero.desktop.settings

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction

class DesktopRoutingProcessDraftMatrixTest {
    @Test
    fun `process picker toggles names without altering other draft fields`() {
        val group = RoutingGroup("id", "Work", false, RoutingGroupAction.Block)
        val original = DesktopRoutingGroupDraft(group).copy(processNames = "ssh\nbrowser")
        val sameName = DesktopRunningProcess("browser", "/opt/other/browser")
        val newName = DesktopRunningProcess("mail", "/usr/bin/mail")
        assertEquals(original, original.withProcess(sameName))
        val removed = original.toggleProcess(sameName)
        assertEquals("ssh", removed.processNames)
        val added = removed.toggleProcess(newName)
        assertEquals("ssh\nmail", added.processNames)
        assertEquals(removed, added.toggleProcess(newName))
        assertEquals(original, removed.toggleProcess(sameName))
        assertEquals(group, added.original)
    }
}
