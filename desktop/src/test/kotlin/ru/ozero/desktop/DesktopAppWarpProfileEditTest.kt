package ru.ozero.desktop

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.filterToOne
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.semantics.SemanticsActions
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.engines.warp.DesktopWarpProfile
import ru.ozero.desktop.engines.warp.DesktopWarpProfileResult
import ru.ozero.desktop.settings.warpProfileAction
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopUserPreferences
import ru.ozero.desktop.settings.DesktopWarpProfileSlot
import ru.ozero.desktop.settings.DesktopWarpProfileStore
import ru.ozero.desktop.settings.DESKTOP_WARP_SETTINGS_SCROLL_TEST_TAG

@OptIn(ExperimentalTestApi::class)
class DesktopAppWarpProfileEditTest {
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
    fun `app rejects invalid WARP edits saves valid edits and discards canceled draft`() {
        val original = profileSlot()
        DesktopWarpProfileStore().save(listOf(original))
        DesktopPreferencesStore().save(
            DesktopUserPreferences(
                lastEngineId = "warp",
                selectedServerId = "warp-profile-${original.id}",
            ),
        )

        DesktopAppTestFixture(home).use { fixture ->
            runComposeUiTest {
                mainClock.autoAdvance = false
                val settingsScroll = LazyListState()
                setContent {
                    fixture.Content(
                        settingsScrollState = settingsScroll,
                    )
                }
                settle()
                openWarpSettings(settingsScroll)

                scrollToWarpTarget(warpProfileAction("Saved WARP", edit = true))
                warpProfileAction("Saved WARP", edit = true).performClick()
                settle()
                editMtu("1280", "invalid")
                onNodeWithText("Сохранить").assertIsDisplayed().performClick()
                settle()
                onNodeWithText("Проверьте значения и сохранение профиля.").assertExists()
                assertEquals(1280, DesktopWarpProfileStore().load().single().profile.config.mtu)

                onNodeWithTag("warp_edit_back").assertContentDescriptionEquals("Назад")
                    .assertIsDisplayed().performClick()
                settle()
                onNodeWithText("Проверьте поля профиля WARP и повторите сохранение.").assertExists()

                scrollToWarpTarget(warpProfileAction("Saved WARP", edit = true))
                warpProfileAction("Saved WARP", edit = true).performClick()
                settle()
                editMtu("1280", "1360")
                onNodeWithText("Сохранить").assertIsDisplayed().performClick()
                settle()
                assertEquals(1360, DesktopWarpProfileStore().load().single().profile.config.mtu)

                scrollToWarpTarget(warpProfileAction("Saved WARP", edit = true))
                warpProfileAction("Saved WARP", edit = true).performClick()
                settle()
                editMtu("1360", "1400")
                onNodeWithTag("warp_edit_back").assertIsDisplayed().performClick()
                settle()
                onNodeWithTag("warp_edit_mtu").assertDoesNotExist()
                warpProfileAction("Saved WARP", edit = true).assertIsDisplayed()
                assertEquals(1360, DesktopWarpProfileStore().load().single().profile.config.mtu)
            }
        }
    }

    private fun ComposeUiTest.editMtu(current: String, replacement: String) {
        val matcher = hasSetTextAction() and hasText(current)
        val field = onNode(matcher)
        val dialogScroll = onNode(
            SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollBy) and hasAnyDescendant(matcher),
        )
        val viewport = dialogScroll.fetchSemanticsNode().boundsInRoot
        val node = field.fetchSemanticsNode()
        val delta = node.positionInRoot.y + node.size.height / 2f - viewport.center.y
        dialogScroll.performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, delta) }
        settle()
        field.assertIsDisplayed().performTextReplacement(replacement)
        settle()
    }

    private fun ComposeUiTest.openWarpSettings(settingsScroll: LazyListState) {
        onAllNodesWithText("Настройки").filterToOne(hasClickAction() and isSelectable())
            .performSemanticsAction(SemanticsActions.OnClick)
        settle()
        scrollSettingsPageToTarget(settingsScroll, DesktopSettingsNavTestTags.WARP)
        onNodeWithTag(DesktopSettingsNavTestTags.WARP).assertIsDisplayed()
            .performSemanticsAction(SemanticsActions.OnClick)
        settle()
    }

    private fun ComposeUiTest.scrollToWarpTarget(target: androidx.compose.ui.test.SemanticsNodeInteraction) {
        val viewport = onNodeWithTag(DESKTOP_WARP_SETTINGS_SCROLL_TEST_TAG)
        val bounds = viewport.fetchSemanticsNode().boundsInRoot
        val node = target.fetchSemanticsNode()
        val delta = node.positionInRoot.y + node.size.height / 2f - bounds.center.y
        viewport.performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, delta) }
        settle()
        target.assertIsDisplayed()
    }

    private fun ComposeUiTest.settle() {
        mainClock.advanceTimeBy(600)
        waitForIdle()
    }

    private fun profileSlot(): DesktopWarpProfileSlot {
        val id = UUID.randomUUID().toString()
        val profile = when (
            val parsed = DesktopWarpProfile.parse(
                warpTestProfileConfig("198.51.100.1:2408"),
            )
        ) {
            is DesktopWarpProfileResult.Parsed -> parsed.profile
            else -> error("Test profile must parse")
        }
        return DesktopWarpProfileSlot(id, "Saved WARP", profile)
    }
}
