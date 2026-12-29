package ru.ozero.desktop

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.runComposeUiTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.warp.DesktopWarpPlatform
import ru.ozero.desktop.settings.DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopUserPreferences
import ru.ozero.desktop.settings.DesktopWarpProfileStore
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.swing.SwingUtilities

@OptIn(ExperimentalTestApi::class)
internal class DesktopWarpPrerequisiteRetryTest : OzeroDesktopAppNavigationTestFixture() {
    @Test
    fun `restored Windows service becomes available without restarting or changing the preferred engine`() {
        DesktopPreferencesStore().save(DesktopUserPreferences(manualEngineId = "SINGBOX"))
        DesktopWarpProfileStore().save(listOf(localWarpSlot("Home WARP")))
        val calls = AtomicInteger()
        val checkingAgain = CountDownLatch(1)
        val release = CountDownLatch(1)
        val probe = DesktopWarpProbe(DesktopWarpPlatform.WINDOWS_X64, isSystemProbe = true) {
            check(!SwingUtilities.isEventDispatchThread())
            val attempt = calls.incrementAndGet()
            if (attempt == 2) {
                checkingAgain.countDown()
                check(release.await(30, TimeUnit.SECONDS))
            }
            windowsWarpSupport(serviceAvailable = attempt > 1)
        }

        DesktopAppTestFixture(home).use { fixture ->
            runComposeUiTest {
                mainClock.autoAdvance = false
                try {
                    setContent {
                        CompositionLocalProvider(LocalDesktopWarpProbe provides probe) {
                            fixture.Content(
                                warpRuntimeSupport = null,
                                windowsServiceHelp = WindowsServiceHelpOverrides(
                                    isWindows = true,
                                    inspect = { WindowsServiceProblem.MISSING },
                                ),
                            )
                        }
                    }
                    waitUntil(timeoutMillis = 10_000) {
                        mainClock.advanceTimeByFrame()
                        onAllNodesWithText("Проверить снова").fetchSemanticsNodes().isNotEmpty()
                    }
                    onNodeWithText("Проверить снова").assertIsEnabled()
                        .performSemanticsAction(SemanticsActions.OnClick)
                    settle()
                    assertTrue(checkingAgain.await(5, TimeUnit.SECONDS))
                    onNodeWithText("Проверить снова").assertIsNotEnabled()
                    onNodeWithText("Проверяем службу…").assertExists()
                    release.countDown()
                    waitUntil(timeoutMillis = 10_000) {
                        mainClock.advanceTimeByFrame()
                        onAllNodesWithText("Служба отвечает на проверку Ozero.").fetchSemanticsNodes().isNotEmpty()
                    }
                    onNodeWithText("Проверить снова").assertIsEnabled()
                    onNodeWithText("Закрыть").performSemanticsAction(SemanticsActions.OnClick)
                    settle()
                    onNodeWithTag("${DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX}WARP").assertIsEnabled()
                    assertEquals("SINGBOX", DesktopPreferencesStore().load().manualEngineId)
                    assertEquals(2, calls.get())
                } finally {
                    release.countDown()
                }
            }
        }
    }
}
