package ru.ozero.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.settings.DesktopAppMode
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopUserPreferences

@OptIn(ExperimentalTestApi::class)
class DesktopOnboardingScreenTest {
    @TempDir
    lateinit var home: Path

    @Test
    fun `intro keeps its disclosure and actions visible when the window narrows`() = runComposeUiTest {
        val width = mutableStateOf(460.dp)
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(width.value, 640.dp)) {
                    DesktopOnboardingScreen(DesktopAppMode.SIMPLE, false, null, {}) { true }
                }
            }
        }
        val skip = onNodeWithTag("onboarding_skip")
        val next = onNodeWithTag("onboarding_next")
        val disclosure = onNodeWithText("инфраструктуру третьих лиц", substring = true)
        val wideSkip = skip.fetchSemanticsNode().boundsInRoot
        val wideNext = next.fetchSemanticsNode().boundsInRoot
        assertEquals(wideSkip.top, wideNext.top)
        assertTrue(wideSkip.right < wideNext.left)
        width.value = 340.dp
        val narrowSkip = skip.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val narrowNext = next.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue(disclosure.assertIsDisplayed().fetchSemanticsNode().boundsInRoot.bottom <= narrowSkip.top)
        assertTrue(narrowSkip.bottom < narrowNext.top)
        assertEquals(narrowSkip.width, narrowNext.width)
        next.performClick()
        onNodeWithTag("onboarding_import").assertIsDisplayed()
    }

    @Test
    fun `fresh installations show setup while existing profiles and legacy preferences bypass it`() {
        for (os in listOf("Linux", "Windows")) {
            val paths = DesktopPaths(os, home, emptyMap())
            assertTrue(shouldShowDesktopOnboarding(paths) { false })
            assertFalse(shouldShowDesktopOnboarding(paths) { true })
            assertFalse(shouldShowDesktopOnboarding(paths) { error("Unavailable") })
            Files.createDirectories(paths.warpProfiles().parent)
            Files.writeString(paths.warpProfiles(), "[]")
            assertFalse(shouldShowDesktopOnboarding(paths) { false })
            assertFalse(Files.exists(paths.preferences()))
        }
    }

    @Test
    fun `interrupted restore resumes setup until the user finishes`() {
        val paths = DesktopPaths("Linux", home, emptyMap())
        val store = DesktopPreferencesStore(paths.preferences())
        val restored = DesktopUserPreferences(ipv6Enabled = true, appMode = DesktopAppMode.EXPERT)
        store.save(restored, onboardingPending = true)
        assertTrue(shouldShowDesktopOnboarding(paths) { false })
        assertEquals(restored, store.load())
        store.save(restored)
        assertFalse(shouldShowDesktopOnboarding(paths) { false })
    }

    @Test
    fun `expert selection persists and setup does not repeat on restart`() = runComposeUiTest {
        val paths = DesktopPaths("Linux", home, emptyMap())
        val store = DesktopPreferencesStore(paths.preferences())
        val busy = mutableStateOf(false)
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(340.dp, 520.dp)) {
                    DesktopOnboardingScreen(
                        initialMode = DesktopAppMode.SIMPLE,
                        importBusy = busy.value,
                        importMessage = null,
                        onImport = { busy.value = true },
                        onComplete = {
                            store.save(DesktopUserPreferences(appMode = it))
                            true
                        },
                    )
                }
            }
        }
        onNodeWithTag("onboarding_next").performClick()
        onNodeWithTag("onboarding_import").performScrollTo().performClick()
        onNodeWithTag("onboarding_skip").assertIsNotEnabled()
        onNodeWithTag("onboarding_next").assertIsNotEnabled()
        runOnIdle { busy.value = false }
        repeat(2) { onNodeWithTag("onboarding_next").performClick() }
        onNodeWithTag("onboarding_mode_simple").assertIsSelected()
        onNodeWithTag("onboarding_mode_expert").performScrollTo().performClick()
        onNodeWithTag("onboarding_mode_expert").assertIsSelected()
        assertTrue(shouldShowDesktopOnboarding(paths) { false })
        onNodeWithTag("onboarding_finish").performClick()
        runOnIdle {
            assertEquals(DesktopUserPreferences(appMode = DesktopAppMode.EXPERT), store.load())
            assertFalse(shouldShowDesktopOnboarding(paths) { false })
        }
    }

    @Test
    fun `skip keeps the current mode and a failed save can be retried`() = runComposeUiTest {
        val calls = mutableListOf<DesktopAppMode>()
        setContent {
            OzeroDesktopTheme {
                DesktopOnboardingScreen(DesktopAppMode.SIMPLE, false, null, {}) {
                    calls.add(it)
                    calls.size > 1
                }
            }
        }
        onNodeWithTag("onboarding_skip").performClick()
        onNodeWithText("Не удалось сохранить режим", substring = true).assertIsDisplayed()
        onNodeWithTag("onboarding_skip").performClick()
        runOnIdle { assertEquals(listOf(DesktopAppMode.SIMPLE, DesktopAppMode.SIMPLE), calls) }
    }
}
