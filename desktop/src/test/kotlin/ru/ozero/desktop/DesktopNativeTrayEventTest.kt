package ru.ozero.desktop

import java.awt.Frame
import java.awt.event.ActionEvent
import javax.swing.SwingUtilities
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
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

    @Test
    fun `tray menu and native show restore the existing window without a system tray`() {
        SwingUtilities.invokeAndWait {
            val frame = Frame("Tray restore").apply { setSize(360, 640) }
            try {
                assertTrayRestoresWindow(frame)
            } finally {
                frame.dispose()
            }
        }
    }
}

internal fun assertTrayRestoresWindow(frame: Frame) {
    val tray = DesktopTrayHost(frame) { error("Showing the window must not request shutdown") }
    val show = tray.showMenuItem()
    val unexpected = { error("Showing the window must not change the connection") }
    val actions = DesktopHomePageActions(
        unexpected, unexpected, { unexpected() }, unexpected, unexpected, unexpected, unexpected, { unexpected() },
    )
    fun verifyRestore(activate: () -> Unit) {
        frame.isVisible = false
        frame.extendedState = frame.extendedState or Frame.ICONIFIED
        repeat(2) {
            activate()
            assertTrue(frame.isShowing)
            assertEquals(0, frame.extendedState and Frame.ICONIFIED)
            assertSame(frame, Frame.getFrames().single { it.isShowing && it.title == frame.title })
        }
    }
    verifyRestore { show.dispatchEvent(ActionEvent(show, ActionEvent.ACTION_PERFORMED, show.actionCommand)) }
    verifyRestore { tray.onNativeEvent("SHOW", DesktopPowerAction.START, actions) }
}
