package ru.ozero.desktop

import androidx.compose.foundation.ScrollState
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import java.nio.file.Files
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
import ru.ozero.desktop.settings.DesktopAppMode
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopRoutingPolicyStore
import ru.ozero.desktop.settings.DesktopUserPreferences
import ru.ozero.shared.routingui.RoutingGroupAction

@OptIn(ExperimentalTestApi::class)
class DesktopAppRoutingPolicySaveFailureTest {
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
    fun `routing policy save failure is visible and a later successful edit clears it`() {
        DesktopPreferencesStore().save(DesktopUserPreferences(appMode = DesktopAppMode.EXPERT))
        val policyFile = home.resolve("policy-store").resolve("routing-policy.json")
        val routingPolicyStore = DesktopRoutingPolicyStore(policyFile)
        val initialConfig = routingPolicyStore.loadConfig().copy(finalAction = RoutingGroupAction.Auto)
        routingPolicyStore.saveConfig(initialConfig)
        val policyDirectory = policyFile.parent
        val displacedDirectory = policyDirectory.resolveSibling("${policyDirectory.fileName}.saved")

        DesktopAppTestFixture(home, routingPolicyStore = routingPolicyStore).use { fixture ->
            runComposeUiTest {
                mainClock.autoAdvance = false
                val splitTunnelScroll = ScrollState(0)
                setContent { fixture.Content(splitTunnelScrollState = splitTunnelScroll) }
                settle()
                onNodeWithText("Туннелирование").performClick()
                settle()
                scrollToEnd(splitTunnelScroll)

                Files.move(policyDirectory, displacedDirectory)
                try {
                    Files.writeString(policyDirectory, "blocked routing policy directory")
                    val blockOption = onNodeWithText("Блокировать")
                    scrollToTarget(splitTunnelScroll, DESKTOP_SPLIT_TUNNEL_SCROLL_TAG, blockOption)
                    blockOption.performClick()
                    settle()
                    val saveError = onNodeWithText("Routing policy directory path is not a real directory")
                    scrollToTarget(splitTunnelScroll, DESKTOP_SPLIT_TUNNEL_SCROLL_TAG, saveError)
                    saveError.assertIsDisplayed()

                    Files.delete(policyDirectory)
                    Files.move(displacedDirectory, policyDirectory)
                    assertEquals(initialConfig, routingPolicyStore.loadConfig())
                    val windows = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)
                    val recoveredAction = if (windows) RoutingGroupAction.Auto else RoutingGroupAction.Direct
                    val directOption = onNodeWithText(if (windows) "Текущий движок" else "Напрямую")
                    scrollToTarget(splitTunnelScroll, DESKTOP_SPLIT_TUNNEL_SCROLL_TAG, directOption)
                    directOption.performClick()
                    settle()
                    assertEquals(
                        initialConfig.copy(finalAction = recoveredAction),
                        routingPolicyStore.loadConfig(),
                    )
                    saveError.assertDoesNotExist()
                    assertEquals(
                        0,
                        onAllNodesWithText("Routing policy parent path is not a directory")
                            .fetchSemanticsNodes().size,
                    )
                } finally {
                    if (Files.exists(displacedDirectory)) {
                        Files.deleteIfExists(policyDirectory)
                        Files.move(displacedDirectory, policyDirectory)
                    }
                }
            }
        }

        val recoveredAction = if (System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) {
            RoutingGroupAction.Auto
        } else {
            RoutingGroupAction.Direct
        }
        assertEquals(initialConfig.copy(finalAction = recoveredAction), routingPolicyStore.loadConfig())
    }

    private fun ComposeUiTest.settle() {
        mainClock.advanceTimeBy(600)
        waitForIdle()
    }

    private fun ComposeUiTest.scrollToEnd(scrollState: ScrollState) {
        mainClock.advanceTimeBy(100)
        runOnIdle { scrollState.dispatchRawDelta(scrollState.maxValue.toFloat()) }
        mainClock.advanceTimeBy(100)
    }
}
