package ru.ozero.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.settings.DesktopAppMode
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopRoutingPolicyStore
import ru.ozero.desktop.settings.DesktopUserPreferences

@OptIn(ExperimentalTestApi::class)
class DesktopAppRoutingPolicyLoadTest {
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
    @Timeout(value = 180, unit = TimeUnit.SECONDS)
    fun `corrupt routing policy is explained without rewriting it`() {
        DesktopPreferencesStore().save(DesktopUserPreferences(appMode = DesktopAppMode.EXPERT))
        val policyFile = home.resolve(".config/ozero/desktop/routing-policy.json")
        Files.createDirectories(policyFile.parent)
        val originalBytes = "{invalid routing policy".toByteArray()
        Files.write(policyFile, originalBytes)
        val routingPolicyStore = DesktopRoutingPolicyStore(policyFile)

        DesktopAppTestFixture(home, routingPolicyStore = routingPolicyStore).use { fixture ->
            runComposeUiTest {
                mainClock.autoAdvance = false
                setContent { fixture.Content() }
                mainClock.advanceTimeBy(600)
                waitForIdle()
                onNodeWithText("Туннелирование").performClick()
                mainClock.advanceTimeBy(600)
                waitForIdle()
                onNodeWithText("Не удалось загрузить правила маршрутизации.").assertIsDisplayed()
            }
        }

        assertArrayEquals(originalBytes, Files.readAllBytes(policyFile))
    }
}
