package ru.ozero.desktop

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.filterToOne
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.runComposeUiTest
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.settings.DesktopEngineOption
import ru.ozero.desktop.settings.DesktopPaths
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
                val scrollState = LazyListState()
                mainClock.autoAdvance = false
                setContent { fixture.Content(settingsScrollState = scrollState) }
                settle()
                openAutoMode(scrollState)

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
                val scrollState = LazyListState()
                mainClock.autoAdvance = false
                setContent { fixture.Content(settingsScrollState = scrollState) }
                settle()
                openAutoMode(scrollState)

                assertEquals(expectedOrder, preferencesStore.load().engineAutoPriority)
                onNodeWithText("1. ByeDPI").assertExists()
                onNodeWithText("2. Sing-box").assertExists()
                onNodeWithText("3. WARP").assertExists()
                onAllNodesWithContentDescription("Выше")[0].assertIsNotEnabled()
                onAllNodesWithContentDescription("Ниже")[2].assertIsNotEnabled()
            }
        }
    }

    @Test
    @Timeout(value = 300, unit = TimeUnit.SECONDS)
    fun `failed auto priority save keeps original order and reports an error`() {
        val preferencesStore = DesktopPreferencesStore()
        val originalOrder = listOf(
            DesktopEngineOption.SINGBOX.name,
            DesktopEngineOption.BYEDPI.name,
            DesktopEngineOption.WARP.name,
        )
        preferencesStore.save(
            DesktopUserPreferences(
                engineAutoPriority = originalOrder,
            ),
        )
        val settingsFile = DesktopPaths.current.preferences()
        val settingsDirectory = settingsFile.parent
        val displacedDirectory = settingsDirectory.resolveSibling("${settingsDirectory.fileName}.saved")
        val originalBytes = Files.readAllBytes(settingsFile)

        DesktopAppTestFixture(home).use { fixture ->
            runComposeUiTest {
                val scrollState = LazyListState()
                mainClock.autoAdvance = false
                setContent { fixture.Content(settingsScrollState = scrollState) }
                settle()
                openAutoMode(scrollState)

                Files.move(settingsDirectory, displacedDirectory)
                try {
                    Files.writeString(settingsDirectory, "blocked preferences directory")
                    onAllNodesWithContentDescription("Ниже")[0].performClick()
                    settle()
                    onNodeWithText("1. Sing-box").assertExists()
                    onNodeWithText("2. ByeDPI").assertExists()
                    onNodeWithText("3. WARP").assertExists()
                    onNodeWithText("Не удалось сохранить порядок Auto-режима.").assertExists()
                    onNode(
                        hasText("Не удалось сохранить порядок Auto-режима.") and hasAnyAncestor(hasScrollAction()),
                    ).assertDoesNotExist()
                    assertArrayEquals(
                        originalBytes,
                        Files.readAllBytes(displacedDirectory.resolve(settingsFile.fileName)),
                    )

                    onNodeWithContentDescription("Назад").performClick()
                    settle()
                    val error = onNodeWithText("Не удалось сохранить порядок Auto-режима.")
                    runOnIdle { scrollState.requestScrollToItem(0) }
                    mainClock.advanceTimeBy(16)
                    error.assertIsDisplayed()
                } finally {
                    Files.deleteIfExists(settingsDirectory)
                    Files.move(displacedDirectory, settingsDirectory)
                }
            }
        }

        assertArrayEquals(originalBytes, Files.readAllBytes(settingsFile))
        assertEquals(originalOrder, preferencesStore.load().engineAutoPriority)
    }

    private fun ComposeUiTest.openAutoMode(scrollState: LazyListState) {
        onAllNodesWithText("Настройки").filterToOne(hasClickAction())
            .performSemanticsAction(SemanticsActions.OnClick)
        settle()
        val autoMode = onAllNodesWithText("Auto-режим").filterToOne(hasClickAction() and !isSelectable())
        scrollToTarget(scrollState, DesktopSettingsNavTestTags.SCROLL_CONTAINER, autoMode)
        autoMode.performSemanticsAction(SemanticsActions.OnClick)
        settle()
    }

    private fun ComposeUiTest.settle() {
        mainClock.advanceTimeBy(600)
        waitForIdle()
    }
}
