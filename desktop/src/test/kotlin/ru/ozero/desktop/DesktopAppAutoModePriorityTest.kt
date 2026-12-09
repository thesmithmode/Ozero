package ru.ozero.desktop

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.filterToOne
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.runComposeUiTest
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.settings.DesktopAppMode
import ru.ozero.desktop.settings.DesktopEngineOption
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopUserPreferences

@OptIn(ExperimentalTestApi::class)
class DesktopAppAutoModePriorityTest {
    @TempDir
    lateinit var home: Path

    private var originalHome: String? = null

    @BeforeEach
    fun isolateUserHome() {
        listOf("XDG_CONFIG_HOME", "XDG_STATE_HOME", "XDG_DATA_HOME", "APPDATA", "LOCALAPPDATA").forEach {
            assumeTrue(System.getenv(it).isNullOrBlank(), "$it must be unset for an isolated app test")
        }
        originalHome = System.getProperty("user.home")
        System.setProperty("user.home", home.toString())
    }

    @AfterEach
    fun restoreUserHome() {
        originalHome?.let { System.setProperty("user.home", it) }
    }

    @Test
    @Timeout(value = 300, unit = TimeUnit.SECONDS)
    fun `manual auto priority reordering persists and boundary actions remain disabled`() {
        val preferencesStore = DesktopPreferencesStore()
        preferencesStore.save(
            DesktopUserPreferences(
                appMode = DesktopAppMode.EXPERT,
                engineAutoPriority = listOf(
                    DesktopEngineOption.SINGBOX.name,
                    DesktopEngineOption.BYEDPI.name,
                    DesktopEngineOption.WARP.name,
                ),
            ),
        )
        val expectedOrder = listOf(
            DesktopEngineOption.BYEDPI.name,
            DesktopEngineOption.SINGBOX.name,
            DesktopEngineOption.WARP.name,
        )

        DesktopAppTestFixture(home).use { fixture ->
            runComposeUiTest {
                mainClock.autoAdvance = false
                setContent { fixture.Content() }
                settle()
                openAutoMode()

                onAllNodesWithContentDescription("Ниже")[0].assertIsEnabled().performClick()
                settle()
                assertEquals(expectedOrder, preferencesStore.load().engineAutoPriority)
                onNodeWithText("1. ByeDPI").assertExists()
                onNodeWithText("2. Sing-box").assertExists()
                onNodeWithText("3. WARP").assertExists()
            }
        }

        DesktopAppTestFixture(home).use { fixture ->
            runComposeUiTest {
                mainClock.autoAdvance = false
                setContent { fixture.Content() }
                settle()
                openAutoMode()

                assertEquals(expectedOrder, preferencesStore.load().engineAutoPriority)
                onNodeWithText("1. ByeDPI").assertExists()
                onNodeWithText("2. Sing-box").assertExists()
                onNodeWithText("3. WARP").assertExists()
                onAllNodesWithContentDescription("Выше")[0].assertIsNotEnabled()
                onAllNodesWithContentDescription("Ниже")[2].assertIsNotEnabled()
            }
        }
    }

    private fun ComposeUiTest.openAutoMode() {
        onAllNodesWithText("Настройки").filterToOne(hasClickAction() and !isSelectable())
            .performSemanticsAction(SemanticsActions.OnClick)
        settle()
        onAllNodesWithText("Auto-режим").filterToOne(hasClickAction() and !isSelectable())
            .performSemanticsAction(SemanticsActions.OnClick)
        settle()
    }

    private fun ComposeUiTest.settle() {
        mainClock.advanceTimeBy(600)
        waitForIdle()
    }
}
