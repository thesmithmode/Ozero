package ru.ozero.app.ui.settings

import android.app.Application
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.settings.SettingsModel

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w320dp-h700dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SettingsScreenContentMatrixTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun selectedLocaleMatrixMarksOnlyTheMatchingRow() {
        val locales = listOf(
            null,
            SettingsModel.LOCALE_RU,
            SettingsModel.LOCALE_EN,
            SettingsModel.LOCALE_ZH_CN,
            SettingsModel.LOCALE_ES,
            SettingsModel.LOCALE_AR,
            SettingsModel.LOCALE_FR,
            SettingsModel.LOCALE_HI,
            SettingsModel.LOCALE_PT,
            SettingsModel.LOCALE_DE,
            SettingsModel.LOCALE_JA,
        )

        assertEquals(locales.map { it.orEmpty() }.toSet(), LocaleApplier.SUPPORTED_TAGS.toSet())

        val selectedTag = mutableStateOf<String?>(locales.first())
        composeRule.setContent {
            OzeroTheme {
                LanguageScreenContent(currentTag = selectedTag.value, onBack = {}, onSelect = {})
            }
        }

        locales.forEach { currentSelection ->
            composeRule.runOnIdle { selectedTag.value = currentSelection }
            composeRule.waitForIdle()
            locales.forEach { tag ->
                val row = composeRule.onNodeWithTag(LanguageScreenTestTags.rowTag(tag))
                composeRule.onNode(hasScrollToIndexAction())
                    .performScrollToNode(hasTestTag(LanguageScreenTestTags.rowTag(tag)))
                row.assertIsDisplayed()
                if (tag == currentSelection) row.assertIsSelected() else row.assertIsNotSelected()
            }
        }
    }

    @Test
    fun priorityPositionMatrixEnablesOnlyValidMoves() {
        val cases = listOf(
            listOf(EngineId.WARP),
            listOf(EngineId.WARP, EngineId.BYEDPI),
            listOf(EngineId.WARP, EngineId.BYEDPI, EngineId.URNETWORK),
            listOf(EngineId.MASQUE, EngineId.WARP, EngineId.FPTN),
            listOf(EngineId.WARP, EngineId.FPTN, EngineId.MASQUE),
        )

        val priorityState = mutableStateOf(cases.first())
        var moves = mutableListOf<Pair<EngineId, Int>>()
        composeRule.setContent {
            OzeroTheme {
                AutoPriorityContent(
                    priority = priorityState.value,
                    onMove = { engine, delta -> moves += engine to delta },
                )
            }
        }

        cases.forEach { priority ->
            moves = mutableListOf()
            composeRule.runOnIdle { priorityState.value = priority }
            composeRule.waitForIdle()
            priority.forEachIndexed { index, engine ->
                val up = composeRule.onNodeWithTag(SettingsTestTags.AUTO_PRIORITY_UP_PREFIX + engine.name)
                val down = composeRule.onNodeWithTag(SettingsTestTags.AUTO_PRIORITY_DOWN_PREFIX + engine.name)
                if (index == 0) up.assertIsNotEnabled() else up.assertIsEnabled()
                if (index == priority.lastIndex) down.assertIsNotEnabled() else down.assertIsEnabled()
                if (index > 0) up.performClick()
                if (index < priority.lastIndex) down.performClick()
            }

            val expectedMoves = priority.flatMapIndexed { index, engine ->
                buildList {
                    if (index > 0) add(engine to -1)
                    if (index < priority.lastIndex) add(engine to 1)
                }
            }
            assertEquals(expectedMoves, moves)
        }
    }
}
