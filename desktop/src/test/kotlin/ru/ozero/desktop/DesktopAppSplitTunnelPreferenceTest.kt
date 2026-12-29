package ru.ozero.desktop

import androidx.compose.foundation.ScrollState
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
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
import ru.ozero.desktop.settings.DesktopSplitTunnelMode
import ru.ozero.desktop.settings.DesktopUserPreferences

@OptIn(ExperimentalTestApi::class)
class DesktopAppSplitTunnelPreferenceTest {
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
    fun `split tunnel mode selection is saved and restored on app startup`() {
        val preferencesStore = DesktopPreferencesStore()
        preferencesStore.save(
            DesktopUserPreferences(
                splitTunnelMode = DesktopSplitTunnelMode.ALL,
            ),
        )

        DesktopAppTestFixture(home).use { fixture ->
            runComposeUiTest {
                mainClock.autoAdvance = false
                val splitTunnelScroll = ScrollState(0)
                setContent { fixture.Content(splitTunnelScrollState = splitTunnelScroll) }
                settle()
                openSplitTunnel()
                val bypassLan = onNodeWithTag("split_tunnel_bypass_lan")
                bypassLan.assertIsOff()
                scrollToTarget(splitTunnelScroll, DESKTOP_SPLIT_TUNNEL_SCROLL_TAG, bypassLan)
                bypassLan.performClick()
                settle()

                onNodeWithTag("split_tunnel_bypass_lan").assertIsOn()
                assertEquals(DesktopSplitTunnelMode.BYPASS_LAN, preferencesStore.load().splitTunnelMode)
            }
        }

        DesktopAppTestFixture(home).use { fixture ->
            runComposeUiTest {
                mainClock.autoAdvance = false
                setContent { fixture.Content() }
                settle()
                openSplitTunnel()

                onNodeWithTag("split_tunnel_bypass_lan").assertIsOn()
            }
        }
    }

    private fun androidx.compose.ui.test.ComposeUiTest.openSplitTunnel() {
        onNode(hasText("Туннелирование") and hasClickAction()).performClick()
        settle()
    }

    private fun androidx.compose.ui.test.ComposeUiTest.settle() {
        mainClock.advanceTimeBy(600)
        waitForIdle()
    }
}
