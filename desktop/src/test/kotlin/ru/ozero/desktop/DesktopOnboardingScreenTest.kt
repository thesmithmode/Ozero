package ru.ozero.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import ru.ozero.app.ui.onboarding.OnboardingPage
import ru.ozero.desktop.settings.BackupCategory
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopStrings
import ru.ozero.desktop.settings.DesktopUserPreferences

@OptIn(ExperimentalTestApi::class)
class DesktopOnboardingScreenTest {
    @TempDir
    lateinit var home: Path

    @Test
    fun `onboarding follows the shared four page order`() {
        assertEquals(
            listOf(OnboardingPage.Language, OnboardingPage.Intro, OnboardingPage.Backup, OnboardingPage.Permissions),
            OnboardingPage.entries.toList(),
        )
    }

    @Test
    fun `intro keeps its disclosure and actions visible when the window narrows`() = runComposeUiTest {
        val width = mutableStateOf(460.dp)
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(width.value, 640.dp)) {
                    DesktopOnboardingScreen(false, null, {}) { true }
                }
            }
        }
        val skip = onNodeWithTag("onboarding_skip")
        val next = onNodeWithTag("onboarding_next")
        onNodeWithText("Выберите язык").assertIsDisplayed()
        next.performClick()
        val disclosure = onNodeWithText("инфраструктуру третьих лиц", substring = true)
        val wideSkip = skip.fetchSemanticsNode().boundsInRoot
        val wideNext = next.fetchSemanticsNode().boundsInRoot
        assertEquals(wideSkip.top, wideNext.top)
        assertTrue(wideSkip.right < wideNext.left)
        assertTrue(kotlin.math.abs(wideSkip.width - wideNext.width) <= 1f)
        width.value = 340.dp
        val narrowSkip = skip.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val narrowNext = next.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue(disclosure.assertIsDisplayed().fetchSemanticsNode().boundsInRoot.bottom <= narrowSkip.top)
        assertTrue(narrowSkip.bottom < narrowNext.top)
        assertEquals(narrowSkip.width, narrowNext.width)
        next.performClick()
        onNodeWithText(DesktopStrings.get("backup_import_button", "ru")).assertIsDisplayed()
    }

    @Test
    fun `fresh installations show setup while existing profiles and legacy preferences bypass it`() {
        for (os in listOf("Linux", "Windows")) {
            val paths = DesktopPaths(os, home, emptyMap())
            assertTrue(shouldShowDesktopOnboarding(paths) { false })
            assertFalse(shouldShowDesktopOnboarding(paths) { true })
            assertFalse(shouldShowDesktopOnboarding(paths) { error("Unavailable") })
            Files.createDirectories(paths.warpProfiles().parent)
            Files.writeString(paths.warpProfiles(), "[]")
            assertFalse(shouldShowDesktopOnboarding(paths) { false })
            assertFalse(Files.exists(paths.preferences()))
        }
    }

    @Test
    fun `interrupted restore resumes setup until the user finishes`() {
        val paths = DesktopPaths("Linux", home, emptyMap())
        val store = DesktopPreferencesStore(paths.preferences())
        val restored = DesktopUserPreferences(ipv6Enabled = true)
        store.save(restored, onboardingPending = true)
        assertTrue(shouldShowDesktopOnboarding(paths) { false })
        assertEquals(restored, store.load())
        store.save(restored)
        assertFalse(shouldShowDesktopOnboarding(paths) { false })
    }

    @Test
    fun `onboarding needs explicit selection and confirmation for private sources`() = runComposeUiTest {
        val restored = mutableListOf<Set<BackupCategory>>()
        setContent {
            OzeroDesktopTheme {
                DesktopOnboardingScreen(
                    importBusy = false,
                    importMessage = null,
                    onImport = { publish ->
                        publish(DesktopBackupPreview(setOf(BackupCategory.GFVPN)) { restored.add(it) })
                    },
                    onComplete = { true },
                )
            }
        }
        repeat(2) { onNodeWithTag("onboarding_next").performClick() }
        onNodeWithText(DesktopStrings.get("backup_import_button", "ru")).performClick()
        onNodeWithTag("onboarding_skip").assertIsNotEnabled()
        onNodeWithTag("onboarding_next").assertIsNotEnabled()
        onNodeWithTag("backup_category_CORE").assertIsNotEnabled()
        onNodeWithTag("backup_category_confirm").assertIsNotEnabled()
        onNodeWithTag("backup_category_GFVPN").assertIsOff().performClick()
        runOnIdle { assertTrue(restored.isEmpty()) }
        onNodeWithTag("backup_category_confirm").performClick()
        onNodeWithTag("backup_category_confirm").assertDoesNotExist()
        runOnIdle { assertEquals(listOf(setOf(BackupCategory.GFVPN)), restored) }
    }

    @Test
    fun `finishing setup persists preferences and does not repeat on restart`() = runComposeUiTest {
        val paths = DesktopPaths("Linux", home, emptyMap())
        val store = DesktopPreferencesStore(paths.preferences())
        val busy = mutableStateOf(false)
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(340.dp, 520.dp)) {
                    DesktopOnboardingScreen(
                        importBusy = busy.value,
                        importMessage = null,
                        onImport = { busy.value = true },
                        onComplete = {
                            store.save(DesktopUserPreferences())
                            true
                        },
                    )
                }
            }
        }
        repeat(2) { onNodeWithTag("onboarding_next").performClick() }
        onNodeWithText("Загрузка из резервной копии").assertIsDisplayed()
        onNodeWithText(DesktopStrings.get("backup_import_button", "ru")).performClick()
        onNodeWithTag("onboarding_skip").assertIsNotEnabled()
        onNodeWithTag("onboarding_next").assertIsNotEnabled()
        runOnIdle { busy.value = false }
        onNodeWithTag("onboarding_next").performClick()
        onNodeWithText("Запрос необходимых разрешений").assertIsDisplayed()
        onNodeWithText(DesktopStrings.get("onboarding_body_3", "ru")).assertIsDisplayed()
        onNodeWithTag("onboarding_mode_simple").assertDoesNotExist()
        onNodeWithTag("onboarding_mode_expert").assertDoesNotExist()
        assertTrue(shouldShowDesktopOnboarding(paths) { false })
        onNodeWithTag("onboarding_finish").performClick()
        runOnIdle {
            assertEquals(DesktopUserPreferences(), store.load())
            assertFalse(shouldShowDesktopOnboarding(paths) { false })
        }
    }

    @Test
    fun `skip can be retried after a failed save`() = runComposeUiTest {
        var calls = 0
        setContent {
            OzeroDesktopTheme {
                DesktopOnboardingScreen(false, null, {}) {
                    calls++
                    calls > 1
                }
            }
        }
        onNodeWithTag("onboarding_skip").performClick()
        onNodeWithText("Не удалось сохранить настройки", substring = true).assertIsDisplayed()
        onNodeWithTag("onboarding_skip").performClick()
        runOnIdle { assertEquals(2, calls) }
    }

    @Test
    fun `English backup page explains restoration and offers settings import`() = runComposeUiTest {
        var imports = 0
        setContent {
            OzeroDesktopTheme(languageTag = "en") {
                DesktopOnboardingScreen(
                    importBusy = false,
                    importMessage = null,
                    onImport = { imports++ },
                    onComplete = { true },
                )
            }
        }
        repeat(2) { onNodeWithTag("onboarding_next").performClick() }
        onNodeWithText(DesktopStrings.get("onboarding_title_2", "en")).assertIsDisplayed()
        onNodeWithText(DesktopStrings.get("onboarding_body_2", "en")).assertIsDisplayed()
        onNodeWithText(DesktopStrings.get("backup_import_button", "en")).performClick()
        runOnIdle { assertEquals(1, imports) }
    }

    @Test
    fun `English permissions and save failure stay in the selected language`() = runComposeUiTest {
        setContent {
            OzeroDesktopTheme(languageTag = "en") {
                DesktopOnboardingScreen(false, null, onImport = {}, onComplete = { false })
            }
        }
        repeat(3) { onNodeWithTag("onboarding_next").performClick() }
        onNodeWithText(DesktopStrings.get("onboarding_body_3", "en")).assertIsDisplayed()
        onNodeWithTag("onboarding_finish").performClick()
        onNodeWithText("Could not save your settings.", substring = true).assertIsDisplayed()
    }

    @ParameterizedTest(name = "{0} backup page")
    @CsvSource("zh-CN", "es", "ar", "fr", "hi", "pt", "de", "ja")
    fun `backup page follows the selected language`(tag: String) = runComposeUiTest {
        val language = mutableStateOf("ru")
        var imports = 0
        setContent {
            OzeroDesktopTheme(languageTag = language.value) {
                DesktopOnboardingScreen(false, null, { imports++ }) { true }
            }
        }
        repeat(2) { onNodeWithTag("onboarding_next").performClick() }
        onNodeWithText(DesktopStrings.get("onboarding_title_2", "ru")).assertIsDisplayed()
        runOnIdle { language.value = tag }
        onNodeWithText(DesktopStrings.get("onboarding_title_2", tag)).assertIsDisplayed()
        onNodeWithText(DesktopStrings.get("onboarding_body_2", tag)).assertIsDisplayed()
        onNodeWithText(DesktopStrings.get("backup_import_button", tag)).performClick()
        runOnIdle { assertEquals(1, imports) }
    }

    @Test
    fun `first page picks the language like Android and the whole setup follows it`() = runComposeUiTest {
        val tag = mutableStateOf<String?>(null)
        val picked = mutableListOf<String?>()
        setContent {
            // System language resolution is covered by DesktopStringsTest; here "system" renders Russian.
            OzeroDesktopTheme(languageTag = DesktopStrings.resolveTag(tag.value ?: "ru")) {
                DesktopOnboardingScreen(
                    importBusy = false,
                    importMessage = null,
                    onImport = {},
                    onComplete = { true },
                    languageTag = tag.value,
                    onLanguageSelect = {
                        picked += it
                        tag.value = it
                    },
                )
            }
        }
        onNodeWithText("Можно изменить позже в настройках").assertIsDisplayed()
        onNodeWithTag("onboarding_locale_system").assertIsSelected()
        DesktopStrings.SUPPORTED_TAGS.forEach {
            val row = "onboarding_locale_" + it.ifEmpty { "system" }
            onNodeWithTag(row).performScrollTo()
            onAllNodes(hasAnyAncestor(hasTestTag(row)) and hasClickAction(), useUnmergedTree = true)
                .assertCountEquals(0)
        }
        onNodeWithTag("onboarding_locale_en").performScrollTo().performClick()
        onNodeWithTag("onboarding_locale_en").assertIsSelected()
        onNodeWithText(DesktopStrings.get("onboarding_language_title", "en")).performScrollTo().assertIsDisplayed()
        onNodeWithText(DesktopStrings.get("onboarding_next", "en")).performClick()
        onNodeWithText(DesktopStrings.get("onboarding_title_1", "en")).assertIsDisplayed()
        onNodeWithTag("onboarding_skip").assertTextEquals(DesktopStrings.get("onboarding_skip", "en"))
        runOnIdle { assertEquals(listOf<String?>("en"), picked) }
    }
}
