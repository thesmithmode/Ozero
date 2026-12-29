package ru.ozero.desktop

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.filterToOne
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.runComposeUiTest
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopSubscriptionStore
import ru.ozero.desktop.settings.DesktopUserPreferences

@OptIn(ExperimentalTestApi::class)
class DesktopAppSubscriptionLoadTest {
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
    fun `malformed subscription store is reported in sing-box settings`() {
        DesktopPreferencesStore().save(DesktopUserPreferences())
        val subscriptionFile = DesktopSubscriptionStore.defaultDesktopSubscriptionFile()
        Files.createDirectories(subscriptionFile.parent)
        Files.writeString(subscriptionFile, "{malformed subscription data")

        DesktopAppTestFixture(home).use { fixture ->
            runComposeUiTest {
                mainClock.autoAdvance = false
                val settingsScroll = LazyListState()
                val singboxScroll = LazyListState()
                setContent {
                    fixture.Content(
                        settingsScrollState = settingsScroll,
                        singboxSettingsScrollState = singboxScroll,
                    )
                }
                settle()
                openSingboxSettings(settingsScroll)
                onNode(hasTestTag("singbox_advanced_settings_button") and hasContentDescription("Настройки"))
                    .assertExists().performClick()
                settle()
                onNodeWithTag("singbox_advanced_more_button").performClick()
                settle()
                onNodeWithText("Состояние").performClick()
                settle()
                onNode(hasText("Не удалось загрузить подписки sing-box.") and hasAnyAncestor(isDialog()))
                    .assertIsDisplayed()
            }
        }

        org.junit.jupiter.api.Assertions.assertEquals(
            "{malformed subscription data",
            Files.readString(subscriptionFile),
        )
    }

    private fun ComposeUiTest.openSingboxSettings(settingsScroll: LazyListState) {
        onAllNodesWithText("Настройки").filterToOne(hasClickAction())
            .performSemanticsAction(SemanticsActions.OnClick)
        settle()
        scrollSettingsPageToTarget(settingsScroll, DesktopSettingsNavTestTags.SINGBOX)
        val singboxEntry = onNodeWithTag(DesktopSettingsNavTestTags.SINGBOX)
        singboxEntry.assertIsDisplayed().performSemanticsAction(SemanticsActions.OnClick)
        settle()
    }

    private fun ComposeUiTest.settle() {
        mainClock.advanceTimeBy(600)
        waitForIdle()
    }
}
