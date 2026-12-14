package ru.ozero.desktop

import androidx.compose.foundation.ScrollState
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.filterToOne
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.runComposeUiTest
import java.nio.file.Path
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.engines.gfvpn.GfVpnDesktopRuntimeSupport
import ru.ozero.desktop.engines.warp.DesktopWarpRuntimeSupport
import ru.ozero.desktop.settings.DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX
import ru.ozero.desktop.settings.DESKTOP_ENGINE_SCROLLBAR_TEST_TAG
import ru.ozero.desktop.settings.DESKTOP_TGWSS_BLOCKER_UI

@OptIn(ExperimentalTestApi::class)
internal abstract class OzeroDesktopAppNavigationTestFixture {
    @TempDir
    lateinit var home: Path

    protected var originalHome: String? = null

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
        onAllNodesWithText(text).filterToOne(hasClickAction() and !isSelectable())
            .performSemanticsAction(SemanticsActions.OnClick)
        settle()
    }

    protected fun ComposeUiTest.clickDock(text: String) {
        onAllNodesWithText(text).filterToOne(hasClickAction() and isSelectable())
            .performSemanticsAction(SemanticsActions.OnClick)
        settle()
    }

    protected fun ComposeUiTest.back() {
        onNode(hasContentDescription("Назад")).performClick()
        settle()
    }

    protected fun withApp(
        splitTunnelScrollState: ScrollState? = null,
        singboxSettingsScrollState: ScrollState? = null,
        warpRuntimeSupport: DesktopWarpRuntimeSupport = windowsWarpSupport(serviceAvailable = false),
        content: ComposeUiTest.() -> Unit,
    ) {
        DesktopAppTestFixture(home).use { fixture ->
            runComposeUiTest {
                mainClock.autoAdvance = false
                val splitTunnelScroll = splitTunnelScrollState ?: ScrollState(0)
                val singboxScroll = singboxSettingsScrollState ?: ScrollState(0)
                setContent {
                    fixture.Content(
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

    protected fun ComposeUiTest.assertEngineChipNavigationBehavior() {
        val warpChip = onNodeWithTag("${DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX}WARP")
        warpChip.assertIsEnabled()
        // Capability-unavailable chips remain actionable as information links and
        // must not enable an unsupported connection attempt.
        warpChip.performClick()
        settle()
        onNodeWithText("Импорт профиля").assertIsDisplayed()
        onNodeWithText(
            "WARP-профили можно зарегистрировать, импортировать, копировать и просматривать. " +
                "Для подключения не выполнены системные требования.",
        ).assertIsDisplayed()
        back()
        onNodeWithContentDescription("Подключить VPN").assertIsNotEnabled()
        for ((engineId, explanation) in listOf(
            "TGWSS" to DESKTOP_TGWSS_BLOCKER_UI,
            "GFVPN" to GfVpnDesktopRuntimeSupport.USER_NOTICE,
        )) {
            onNodeWithTag(DESKTOP_ENGINE_SCROLLBAR_TEST_TAG).performMouseInput {
                moveTo(centerLeft.copy(x = 2f))
                press()
                moveTo(center)
                moveTo(centerRight)
                release()
            }
            val engineChip = onNodeWithTag("$DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX$engineId")
            engineChip.assertIsDisplayed().performClick()
            settle()
            onNodeWithText(explanation).assertIsDisplayed()
            back()
            onNodeWithTag("${DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX}WARP")
                .fetchSemanticsNode()
                .config[SemanticsProperties.Selected]
                .let { assertTrue(it, "$engineId must not replace the selected WARP engine") }
        }
    }
}
