package ru.ozero.desktop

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
import ru.ozero.desktop.settings.DesktopAppMode
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopRoutingPolicyStore
import ru.ozero.desktop.settings.DesktopUserPreferences
import ru.ozero.desktop.vpn.routing.DesktopRoutingAction
import ru.ozero.desktop.vpn.routing.DesktopRoutingPolicy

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
        val policyFile = home.resolve(".config/ozero/desktop/routing-policy.json")
        val routingPolicyStore = DesktopRoutingPolicyStore(policyFile)
        val initialPolicy = routingPolicyStore.load()
        val policyDirectory = policyFile.parent
        val displacedDirectory = policyDirectory.resolveSibling("${policyDirectory.fileName}.saved")

        DesktopAppTestFixture(home, routingPolicyStore = routingPolicyStore).use { fixture ->
            runComposeUiTest {
                mainClock.autoAdvance = false
                setContent { fixture.Content() }
                settle()
                onNodeWithText("Туннелирование").performClick()
                settle()

                Files.move(policyDirectory, displacedDirectory)
                try {
                    Files.writeString(policyDirectory, "blocked routing policy directory")
                    scrollTo(onNodeWithText("Напрямую")).performClick()
                    settle()
                    scrollTo(onNodeWithText("Routing policy parent path is not a directory")).assertIsDisplayed()

                    Files.delete(policyDirectory)
                    Files.move(displacedDirectory, policyDirectory)
                    assertEquals(initialPolicy, routingPolicyStore.load())
                    scrollTo(onNodeWithText("Блокировать")).performClick()
                    settle()
                    assertEquals(
                        DesktopRoutingPolicy(DesktopRoutingAction.BLOCK, emptyList()),
                        routingPolicyStore.load(),
                    )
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

        assertEquals(DesktopRoutingPolicy(DesktopRoutingAction.BLOCK, emptyList()), routingPolicyStore.load())
    }

    private fun ComposeUiTest.settle() {
        mainClock.advanceTimeBy(600)
        waitForIdle()
    }
}
