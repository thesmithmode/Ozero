package ru.ozero.desktop

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.filterToOne
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runComposeUiTest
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
class DesktopAppWarpProfileLifecycleTest {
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
    fun `WARP profile lifecycle persists selection cancellation fallback and final deletion`() {
        val first = profileSlot("Home WARP", "198.51.100.11:2408")
        val second = profileSlot("Travel WARP", "198.51.100.12:2408")
        val profileStore = DesktopWarpProfileStore()
        profileStore.save(listOf(first, second))
        val preferencesStore = DesktopPreferencesStore()
        preferencesStore.save(
            DesktopUserPreferences(
                lastEngineId = "warp",
                selectedServerId = "warp-profile-${first.id}",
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
                assertWarpSelection("Home WARP")

                selectProfilesAndCancelEdit(first, second, profileStore, preferencesStore)
                deleteProfiles(second, profileStore, preferencesStore)
            }
        }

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
                val emptyMessage = onNodeWithText("Конфиг не сгенерирован")
                scrollToWarpTarget(emptyMessage)
                emptyMessage.assertIsDisplayed()
                assertEquals(emptyList<DesktopWarpProfileSlot>(), profileStore.load())
                assertEquals(null, preferencesStore.load().selectedServerId)
            }
        }
    }

    private fun ComposeUiTest.selectProfilesAndCancelEdit(
        first: DesktopWarpProfileSlot,
        second: DesktopWarpProfileSlot,
        profileStore: DesktopWarpProfileStore,
        preferencesStore: DesktopPreferencesStore,
    ) {
        val travelProfile = onAllNodesWithText("Travel WARP").filterToOne(isSelectable())
        scrollToWarpTarget(travelProfile)
        travelProfile.performSemanticsAction(SemanticsActions.OnClick)
        settle()
        assertWarpSelection("Travel WARP")
        assertEquals("warp-profile-${second.id}", preferencesStore.load().selectedServerId)

        val homeProfile = onAllNodesWithText("Home WARP").filterToOne(isSelectable())
        scrollToWarpTarget(homeProfile)
        homeProfile.performSemanticsAction(SemanticsActions.OnClick)
        settle()
        assertWarpSelection("Home WARP")

        val edit = warpProfileAction("Home WARP", edit = true)
        scrollToWarpTarget(edit)
        edit.performClick()
        settle()
        onNodeWithTag("warp_edit_name").performTextReplacement("Discarded")
        settle()
        onNodeWithTag("warp_edit_back").assertIsDisplayed().performClick()
        settle()
        assertWarpSelection("Home WARP")
        assertEquals(listOf(first.id, second.id), profileStore.load().map(DesktopWarpProfileSlot::id))
        assertEquals(listOf(first.name, second.name), profileStore.load().map(DesktopWarpProfileSlot::name))
    }

    private fun ComposeUiTest.deleteProfiles(
        second: DesktopWarpProfileSlot,
        profileStore: DesktopWarpProfileStore,
        preferencesStore: DesktopPreferencesStore,
    ) {
        clickDeleteButton("Home WARP")
        onNodeWithText("Удалить профиль?").assertDoesNotExist()
        settle()
        assertWarpSelection("Travel WARP")
        assertEquals(listOf(second.id), profileStore.load().map(DesktopWarpProfileSlot::id))
        assertEquals("warp-profile-${second.id}", preferencesStore.load().selectedServerId)

        clickDeleteButton("Travel WARP")
        onNodeWithText("Удалить профиль?").assertDoesNotExist()
        settle()
        val emptyMessage = onNodeWithText("Конфиг не сгенерирован")
        scrollToWarpTarget(emptyMessage)
        emptyMessage.assertIsDisplayed()
        assertEquals(emptyList<DesktopWarpProfileSlot>(), profileStore.load())
        assertEquals(null, preferencesStore.load().selectedServerId)
    }

    private fun ComposeUiTest.assertWarpSelection(name: String) {
        val selected = onAllNodesWithText(name).filterToOne(isSelectable())
        scrollToWarpTarget(selected)
        selected.assertIsSelected()
        listOf("Home WARP", "Travel WARP").filterNot { it == name }.forEach { otherName ->
            if (onAllNodesWithText(otherName).fetchSemanticsNodes().isNotEmpty()) {
                val other = onAllNodesWithText(otherName).filterToOne(isSelectable())
                scrollToWarpTarget(other)
                other.assertIsNotSelected()
            }
        }
    }

    private fun ComposeUiTest.clickDeleteButton(name: String) {
        val button = warpProfileAction(name, edit = false)
        scrollToWarpTarget(button)
        button.performClick()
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

    private fun ComposeUiTest.settle() {
        mainClock.advanceTimeBy(600)
        waitForIdle()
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

    private fun profileSlot(name: String, endpoint: String): DesktopWarpProfileSlot {
        val profile = when (
            val parsed = DesktopWarpProfile.parse(
                warpTestProfileConfig(endpoint),
            )
        ) {
            is DesktopWarpProfileResult.Parsed -> parsed.profile
            else -> error("Test profile must parse")
        }
        return DesktopWarpProfileSlot(UUID.randomUUID().toString(), name, profile)
    }
}
