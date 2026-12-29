package ru.ozero.desktop

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.filterToOne
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.runComposeUiTest
import java.nio.file.Path
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.engines.warp.DesktopWarpRuntimeSupport
import ru.ozero.desktop.settings.DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX
import ru.ozero.desktop.settings.DesktopPreferencesStore

@OptIn(ExperimentalTestApi::class)
internal abstract class OzeroDesktopAppNavigationTestFixture {
    @TempDir
    lateinit var home: Path

    protected var originalHome: String? = null
    protected var settingsOverviewScrollState: LazyListState? = null

    @BeforeEach
    fun isolateUserHome() {
        // Stores prefer these variables over user.home; only run when they cannot redirect
        // the app away from the temporary home.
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

    // The app root runs periodic status effects, so the test clock is advanced in bounded steps
    // instead of waiting for an idle state that never arrives.
    protected fun ComposeUiTest.settle() {
        mainClock.advanceTimeBy(600)
        waitForIdle()
    }

    protected fun ComposeUiTest.clickText(text: String) {
        val target = onAllNodesWithText(text).filterToOne(hasClickAction() and !isSelectable())
        if (onAllNodesWithTag(DesktopSettingsNavTestTags.SCROLL_CONTAINER).fetchSemanticsNodes().isNotEmpty()) {
            settingsOverviewScrollState?.let { scrollToTarget(it, DesktopSettingsNavTestTags.SCROLL_CONTAINER, target) }
        }
        target.performSemanticsAction(SemanticsActions.OnClick)
        settle()
    }

    protected fun ComposeUiTest.clickDock(text: String) {
        onAllNodesWithText(text).filterToOne(hasClickAction() and isSelectable())
            .performSemanticsAction(SemanticsActions.OnClick)
        settle()
    }

    protected fun ComposeUiTest.backControl(): SemanticsNodeInteraction {
        val tags = listOf("singbox_advanced_back", "singbox_back_button", "byedpi_back", "fptn_back", "urnetwork_back")
        val tag = tags.firstOrNull { onAllNodesWithTag(it).fetchSemanticsNodes().isNotEmpty() }
        return if (tag != null) onNodeWithTag(tag) else onNode(hasContentDescription("Назад"))
    }

    protected fun ComposeUiTest.back() {
        backControl().assertIsDisplayed().assertIsEnabled().performClick()
        settle()
    }

    protected fun ComposeUiTest.openSingboxAdd(label: String) {
        onNodeWithTag("singbox_add_button").assertIsEnabled().performClick()
        settle()
        onNodeWithText(label).assertIsEnabled().performClick()
        settle()
    }

    protected fun withApp(
        splitTunnelScrollState: ScrollState? = null,
        homeScrollState: ScrollState? = null,
        singboxSettingsScrollState: LazyListState? = null,
        warpRuntimeSupport: DesktopWarpRuntimeSupport = windowsWarpSupport(serviceAvailable = false),
        content: ComposeUiTest.() -> Unit,
    ) {
        DesktopAppTestFixture(home).use { fixture ->
            runComposeUiTest {
                mainClock.autoAdvance = false
                val splitTunnelScroll = splitTunnelScrollState ?: ScrollState(0)
                fixture.homeScrollState = homeScrollState
                val singboxScroll = singboxSettingsScrollState ?: LazyListState()
                val settingsScroll = LazyListState()
                settingsOverviewScrollState = settingsScroll
                setContent {
                    fixture.Content(
                        settingsScrollState = settingsScroll,
                        singboxSettingsScrollState = singboxScroll,
                        splitTunnelScrollState = splitTunnelScroll,
                        warpRuntimeSupport = warpRuntimeSupport,
                    )
                }
                settle()
                content()
            }
        }
    }

    protected fun ComposeUiTest.scrollToEnd(scrollState: ScrollState) {
        runOnIdle {
            assertTrue(scrollState.maxValue > 0)
            scrollState.dispatchRawDelta(scrollState.maxValue.toFloat())
        }
        mainClock.advanceTimeBy(100)
    }

    protected fun ComposeUiTest.scrollTo(scrollState: ScrollState, node: SemanticsNodeInteraction) {
        repeat(30) {
            if (runCatching { node.assertIsDisplayed() }.isSuccess) return
            val remaining = scrollState.maxValue - scrollState.value
            if (remaining <= 0) return@repeat
            runOnIdle { scrollState.dispatchRawDelta(minOf(240, remaining).toFloat()) }
            mainClock.advanceTimeBy(16)
        }
        node.assertIsDisplayed()
    }

    protected fun ComposeUiTest.scrollToStart(scrollState: ScrollState) {
        runOnIdle { scrollState.dispatchRawDelta(-scrollState.value.toFloat()) }
        mainClock.advanceTimeBy(100)
    }

    protected fun ComposeUiTest.scrollTo(scrollState: LazyListState, node: SemanticsNodeInteraction) {
        if (runCatching { node.assertIsDisplayed() }.isSuccess) return
        scrollToStart(scrollState)
        repeat(50) {
            if (runCatching { node.assertIsDisplayed() }.isSuccess) return
            if (!scrollState.canScrollForward) return@repeat
            runOnIdle { scrollState.dispatchRawDelta(240f) }
            mainClock.advanceTimeBy(16)
        }
        node.assertIsDisplayed()
    }

    protected fun ComposeUiTest.scrollToStart(scrollState: LazyListState) {
        runOnIdle { scrollState.requestScrollToItem(0) }
        mainClock.advanceTimeBy(100)
    }

    protected fun ComposeUiTest.assertEngineChipNavigationBehavior() {
        val singboxChip = onNodeWithTag("${DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX}SINGBOX")
        val warpChip = onNodeWithTag("${DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX}WARP")
        // A paused test clock cannot drive performScrollTo's suspending scroll animation.
        // Select through semantics, then verify the row's own selected-chip scrolling.
        singboxChip.assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
        settle()
        singboxChip.assertIsSelected().assertIsDisplayed()
        warpChip.assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
        settle()
        warpChip.assertIsSelected().assertIsDisplayed()
        assertEquals("WARP", DesktopPreferencesStore().load().manualEngineId)
        onNodeWithContentDescription("Подключить VPN").assertIsEnabled()

        onNodeWithTag("${DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX}TGWSS").assertDoesNotExist()
        warpChip.assertIsSelected()
        assertEquals("WARP", DesktopPreferencesStore().load().manualEngineId)
    }
}
