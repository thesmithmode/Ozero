package ru.ozero.desktop

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.filterToOne
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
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
import ru.ozero.desktop.settings.DESKTOP_SPLIT_TUNNEL_SCROLL_TAG
import ru.ozero.desktop.settings.DesktopPreferencesStore

@OptIn(ExperimentalTestApi::class)
class DesktopAppDnsPreferenceTest {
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
    fun `DNS preset change is saved through settings and restored on app startup`() {
        val preferencesStore = DesktopPreferencesStore()
        assertEquals("cf", preferencesStore.load().dnsPresetId)

        DesktopAppTestFixture(home).use { fixture ->
            runComposeUiTest {
                mainClock.autoAdvance = false
                val settingsScroll = LazyListState()
                val splitTunnelScroll = ScrollState(0)
                setContent {
                    fixture.Content(settingsScrollState = settingsScroll, splitTunnelScrollState = splitTunnelScroll)
                }
                settle()
                openSettings(settingsScroll)
                openDnsSettings(splitTunnelScroll)
                onNodeWithText("DNS-сервер").performClick()
                onNodeWithTag("desktop-dns-preset-google").performClick()
                settle()
                assertEquals("google", preferencesStore.load().dnsPresetId)
                onNodeWithText("Google · 8.8.8.8").assertExists()
            }
        }

        DesktopAppTestFixture(home).use { fixture ->
            runComposeUiTest {
                mainClock.autoAdvance = false
                val settingsScroll = LazyListState()
                val splitTunnelScroll = ScrollState(0)
                setContent {
                    fixture.Content(settingsScrollState = settingsScroll, splitTunnelScrollState = splitTunnelScroll)
                }
                settle()
                openSettings(settingsScroll)
                openDnsSettings(splitTunnelScroll)
                onNodeWithText("Google · 8.8.8.8").assertExists()
            }
        }
    }

    private fun ComposeUiTest.openSettings(settingsScroll: LazyListState) {
        onAllNodesWithText("Настройки").filterToOne(hasClickAction())
            .performSemanticsAction(SemanticsActions.OnClick)
        settle()
        scrollToEnd(settingsScroll)
        settle()
    }

    private fun ComposeUiTest.openDnsSettings(splitTunnelScroll: ScrollState) {
        onAllNodesWithText("Раздельное туннелирование").filterToOne(hasClickAction() and !isSelectable())
            .performSemanticsAction(SemanticsActions.OnClick)
        settle()
        val dns = onAllNodesWithText("DNS для TUN").filterToOne(hasClickAction() and !isSelectable())
        scrollToTarget(splitTunnelScroll, DESKTOP_SPLIT_TUNNEL_SCROLL_TAG, dns)
        dns.performSemanticsAction(SemanticsActions.OnClick)
        settle()
    }

    private fun ComposeUiTest.settle() {
        mainClock.advanceTimeBy(600)
        waitForIdle()
    }

    private fun ComposeUiTest.scrollToEnd(scrollState: LazyListState) {
        mainClock.advanceTimeBy(100)
        runOnIdle { scrollState.requestScrollToItem(4) }
        mainClock.advanceTimeBy(100)
    }
}
