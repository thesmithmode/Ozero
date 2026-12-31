package ru.ozero.desktop

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.filterToOne
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNode
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.runComposeUiTest
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import ru.ozero.app.ui.settings.LanguageScreenTestTags
import ru.ozero.app.ui.settings.SharedLanguageScreen
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopStrings
import ru.ozero.desktop.settings.DesktopUserPreferences

@OptIn(ExperimentalTestApi::class)
class DesktopLanguageDirectionTest {
    @TempDir
    lateinit var home: Path
    private var originalHome: String? = null

    @BeforeEach
    fun isolateHome() {
        listOf("XDG_CONFIG_HOME", "XDG_STATE_HOME", "XDG_DATA_HOME", "APPDATA", "LOCALAPPDATA").forEach {
            assumeTrue(System.getenv(it).isNullOrBlank(), "$it must be unset for an isolated app test")
        }
        originalHome = System.getProperty("user.home")
        System.setProperty("user.home", home.toString())
    }

    @AfterEach
    fun restoreHome() {
        originalHome?.let { System.setProperty("user.home", it) }
    }

    @Test
    @Timeout(value = 300, unit = TimeUnit.SECONDS)
    fun `language selection mirrors navigation and updates text without restarting`() {
        DesktopPreferencesStore().save(DesktopUserPreferences(languageTag = "ru"))
        DesktopAppTestFixture(home).use { fixture ->
            runComposeUiTest {
                val settingsScrollState = LazyListState()
                mainClock.autoAdvance = false
                setContent { fixture.Content(settingsScrollState = settingsScrollState) }
                mainClock.advanceTimeBy(600)
                onAllNodesWithText("Настройки").filterToOne(hasClickAction()).performClick()
                mainClock.advanceTimeBy(600)
                runOnIdle { settingsScrollState.requestScrollToItem(8) }
                mainClock.advanceTimeBy(200)
                onAllNodesWithText("Язык").filterToOne(hasClickAction()).performClick()
                mainClock.advanceTimeBy(600)

                listOf("ar" to "اللغة", "ru" to "Язык", "ar" to "اللغة", "en" to "Language").forEach {
                    (tag, title) ->
                    onNode(hasScrollToIndexAction() and hasAnyAncestor(hasTestTag(LanguageScreenTestTags.SCREEN)))
                        .performScrollToIndex(DesktopStrings.SUPPORTED_TAGS.indexOf(tag))
                    onNodeWithTag(LanguageScreenTestTags.rowTag(tag)).performClick()
                    mainClock.advanceTimeBy(600)
                    onNodeWithTag(LanguageScreenTestTags.rowTag(tag)).assertIsSelected()
                    val back = onNodeWithTag(LanguageScreenTestTags.BACK).assertIsDisplayed()
                        .fetchSemanticsNode().boundsInRoot
                    val titleBounds = onNodeWithText(title).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                    assertTrue(if (tag == "ar") back.left > titleBounds.right else back.right < titleBounds.left)
                }
            }
        }
    }
}

@OptIn(ExperimentalTestApi::class)
class DesktopLanguageDirectionWithoutStoreTest {
    @Test
    fun `shared language navigation follows live direction changes`() = runComposeUiTest {
        var selected by mutableStateOf("ru")
        var backs = 0
        val titles = mapOf("ar" to "اللغة", "ru" to "Язык", "en" to "Language")
        val locales = listOf("ru" to "Русский", "ar" to "العربية", "en" to "English")
        setContent {
            OzeroDesktopTheme(languageTag = selected) {
                SharedLanguageScreen(
                    locales = locales,
                    currentTag = selected,
                    title = titles.getValue(selected),
                    backLabel = "Back",
                    onBack = { backs++ },
                    onSelect = { selected = requireNotNull(it) },
                )
            }
        }

        listOf("ar", "ru", "ar", "en").forEach { tag ->
            onNodeWithTag(LanguageScreenTestTags.rowTag(tag)).performClick().assertIsSelected()
            val back = onNodeWithTag(LanguageScreenTestTags.BACK).assertIsDisplayed()
                .fetchSemanticsNode().boundsInRoot
            val title = onNodeWithText(titles.getValue(tag)).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertTrue(if (tag == "ar") back.left > title.right else back.right < title.left)
            val row = onNodeWithTag(LanguageScreenTestTags.rowTag(tag)).fetchSemanticsNode().boundsInRoot
            val label = onNodeWithText(locales.first { it.first == tag }.second, useUnmergedTree = true)
                .fetchSemanticsNode().boundsInRoot
            assertTrue(if (tag == "ar") label.center.x > row.center.x else label.center.x < row.center.x)
        }
        onNodeWithTag(LanguageScreenTestTags.BACK).performClick()
        runOnIdle { assertEquals(1, backs) }
    }
}
