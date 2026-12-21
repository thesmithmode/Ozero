package ru.ozero.desktop

import androidx.compose.foundation.ScrollState
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.filterToOne
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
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
class DesktopAppIpv6PreferenceTest {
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
    fun `unsupported engine IPv6 preference persists on success and stays unchanged on save failure`() {
        DesktopPreferencesStore().save(
            DesktopUserPreferences(
                manualEngineId = DesktopEngineOption.OPERA.name,
                ipv6Enabled = true,
            ),
        )
        val settingsFile = DesktopPaths.current.preferences()
        val settingsDirectory = settingsFile.parent
        val displacedDirectory = settingsDirectory.resolveSibling("${settingsDirectory.fileName}.saved")
        var lastSuccessfulBytes: ByteArray? = null

        DesktopAppTestFixture(home).use { fixture ->
            runComposeUiTest {
                mainClock.autoAdvance = false
                val settingsScroll = ScrollState(0)
                setContent { fixture.Content(settingsScrollState = settingsScroll) }
                settle()
                openSettings()

                val warning = onNodeWithText(
                    "Выбранный движок не маршрутизирует IPv6 через VPN. " +
                        "Переключатель сохраняет настройку только для движков с поддержкой IPv6.",
                )
                scrollTo(settingsScroll, warning)
                warning.assertIsDisplayed()
                scrollTo(settingsScroll, onNodeWithTag("desktop-ipv6-toggle"))
                val toggle = onNodeWithTag("desktop-ipv6-toggle")
                toggle.assertIsOn().performClick()
                settle()
                assertEquals(false, DesktopPreferencesStore().load().ipv6Enabled)

                toggle.performClick()
                settle()
                assertEquals(true, DesktopPreferencesStore().load().ipv6Enabled)
                lastSuccessfulBytes = Files.readAllBytes(settingsFile)

                Files.move(settingsDirectory, displacedDirectory)
                try {
                    Files.writeString(settingsDirectory, "blocked preferences directory")
                    toggle.performClick()
                    settle()
                    val saveError = onNodeWithText("Не удалось сохранить настройку IPv6.")
                    runOnIdle { settingsScroll.dispatchRawDelta(-settingsScroll.value.toFloat()) }
                    mainClock.advanceTimeBy(16)
                    scrollTo(settingsScroll, saveError)
                    saveError.assertIsDisplayed()
                    toggle.assertIsOn()
                    assertArrayEquals(
                        requireNotNull(lastSuccessfulBytes),
                        Files.readAllBytes(displacedDirectory.resolve(settingsFile.fileName)),
                    )
                } finally {
                    Files.deleteIfExists(settingsDirectory)
                    Files.move(displacedDirectory, settingsDirectory)
                }
            }
        }

        assertArrayEquals(requireNotNull(lastSuccessfulBytes), Files.readAllBytes(settingsFile))
        assertEquals(true, DesktopPreferencesStore().load().ipv6Enabled)
    }

    private fun ComposeUiTest.openSettings() {
        onAllNodesWithText("Настройки").filterToOne(hasClickAction())
            .performClick()
        settle()
    }

    private fun ComposeUiTest.scrollTo(
        scrollState: ScrollState,
        node: androidx.compose.ui.test.SemanticsNodeInteraction,
    ) {
        while (true) {
            if (runCatching { node.assertIsDisplayed() }.isSuccess) return
            val remaining = scrollState.maxValue - scrollState.value
            if (remaining <= 0) break
            val delta = minOf(200, remaining).toFloat()
            runOnIdle { scrollState.dispatchRawDelta(delta) }
            mainClock.advanceTimeBy(16)
        }
        node.assertIsDisplayed()
    }

    private fun ComposeUiTest.settle() {
        mainClock.advanceTimeBy(600)
        waitForIdle()
    }
}
