package ru.ozero.desktop

import java.awt.Frame
import java.awt.GraphicsEnvironment
import java.awt.event.WindowEvent
import java.nio.file.Files
import java.time.Instant
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import javax.swing.SwingUtilities
import kotlin.concurrent.thread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import ru.ozero.desktop.settings.DesktopLogStore
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopUserPreferences
import ru.ozero.desktop.vpn.routing.DesktopRuleSetStore

@EnabledOnOs(OS.LINUX)
internal class MainDesktopWindowLifecycleTest : MainOrchestrationFixture() {
    @Test
    fun `the real desktop window opens and shuts down without connecting or changing preferences`() {
        assumeFalse(GraphicsEnvironment.isHeadless(), "The desktop window requires X11 or Xvfb")
        val preferences = DesktopUserPreferences(autoConnect = false, manualEngineId = "SINGBOX")
        DesktopPreferencesStore().save(preferences)
        // Keep the hourly scheduler offline while exercising the real window and its effects.
        val rules = DesktopPaths.current.ruleSets()
        assertTrue(rules.startsWith(home))
        Files.createDirectories(rules)
        val state = rules.resolve("state.json")
        val fresh = """{"lastUpdate":"${Instant.now()}"}"""
        Files.writeString(state, fresh)
        assertFalse(DesktopRuleSetStore(rules).isUpdateDue())
        val logs = DesktopLogStore()
        val application = FutureTask { runDesktopApplication(exitProcessOnExit = false) }
        thread(isDaemon = true, name = "desktop-window-lifecycle", block = application::run)
        val frame = runBlocking {
            withTimeout(30_000) {
                var visible: Frame? = null
                while (visible == null) {
                    if (application.isDone) error("Application exited before opening its window: ${application.get()}")
                    delay(50)
                    visible = withContext(Dispatchers.Main) {
                        Frame.getFrames().singleOrNull { it.isShowing && it.title == "Ozero VPN" }
                    }
                }
                visible
            }
        }
        try {
            runBlocking {
                withTimeout(15_000) {
                    while (logs.readRecent().none { "Desktop запущен:" in it }) delay(50)
                }
            }
            SwingUtilities.invokeAndWait {
                check(frame.width > 0 && frame.height > 0)
                assertTrayRestoresWindow(frame)
            }
        } finally {
            SwingUtilities.invokeLater { frame.dispatchEvent(WindowEvent(frame, WindowEvent.WINDOW_CLOSING)) }
            application.get(30, TimeUnit.SECONDS)
        }
        SwingUtilities.invokeAndWait { check(!frame.isDisplayable) }
        assertEquals(preferences, DesktopPreferencesStore().load())
        assertEquals(fresh, Files.readString(state))
        assertTrue(Files.notExists(DesktopPaths.current.trafficHistory()))
    }
}
