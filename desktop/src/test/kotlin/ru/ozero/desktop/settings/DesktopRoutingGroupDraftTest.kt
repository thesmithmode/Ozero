package ru.ozero.desktop.settings

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction

class DesktopRoutingGroupDraftTest {
    private val empty = RoutingGroup("group-1", "Новая группа", false, RoutingGroupAction.Auto)

    @Test
    fun `picked processes are appended once`() {
        val process = DesktopRunningProcess("telegram-desktop", "/opt/Telegram/telegram-desktop")
        val draft = DesktopRoutingGroupDraft(empty).withProcess(process).withProcess(process)
        assertEquals("telegram-desktop", draft.processNames)
        assertEquals("ssh\ntelegram-desktop", draft.copy(processNames = "ssh").withProcess(process).processNames)
    }

}
