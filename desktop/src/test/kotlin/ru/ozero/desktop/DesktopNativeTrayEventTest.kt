package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

internal class DesktopNativeTrayEventTest {
    @Test
    fun `native tray accepts only the current power command and forwards window actions`() {
        val events = mutableListOf<String>()
        val actions = DesktopHomePageActions(
            {}, {}, { true }, { events += "cancel" }, { events += "connect" },
            { events += "stop" }, { events += "other" }, {},
        )
        fun dispatch(event: String, action: DesktopPowerAction) {
            dispatchNativeTrayEvent(event, action, actions, { events += "show" }, { events += "quit" })
        }
        dispatch("SHOW", DesktopPowerAction.BUSY)
        dispatch("POWER\tSTART", DesktopPowerAction.START)
        dispatch("POWER\tSTART", DesktopPowerAction.CANCEL)
        dispatch("POWER\tCANCEL", DesktopPowerAction.CANCEL)
        dispatch("POWER\tBUSY", DesktopPowerAction.BUSY)
        dispatch("POWER\tSTOP", DesktopPowerAction.STOP)
        dispatch("POWER\tSTOP", DesktopPowerAction.STOP_OTHER)
        dispatch("POWER\tSTOP_OTHER", DesktopPowerAction.STOP_OTHER)
        dispatch("QUIT", DesktopPowerAction.UNAVAILABLE)
        assertEquals(listOf("show", "connect", "cancel", "stop", "other", "quit"), events)
    }
}
