package ru.ozero.app.ui.settings

import android.app.Application
import android.content.Context
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.R
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.enginescore.settings.SettingsModel

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w320dp-h700dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SettingsScreenStateMatrixTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun returningToLoadingHidesSettingsAndKeepsBackAvailable() {
        val state = mutableStateOf<SettingsUiState>(SettingsUiState.Loading)
        var backCount = 0
        composeRule.setContent {
            OzeroTheme {
                SettingsScreenContent(
                    state = state.value,
                    onBack = { backCount++ },
                    onIpv6Toggle = {},
                    onAutoStartToggle = {},
                    onManualEngineSelect = {},
                )
            }
        }

        composeRule.onNodeWithTag(SettingsTestTags.LOADING).assertIsDisplayed()
        composeRule.onNodeWithTag(SettingsTestTags.SECTION_CONNECTION).assertDoesNotExist()
        composeRule.onNodeWithTag(SettingsTestTags.BACK).performClick()
        composeRule.runOnIdle { state.value = SettingsUiState.Content(SettingsModel.DEFAULT) }
        composeRule.onNodeWithTag(SettingsTestTags.LOADING).assertDoesNotExist()
        composeRule.onNodeWithTag(SettingsTestTags.SECTION_CONNECTION).assertIsDisplayed()
        composeRule.runOnIdle { state.value = SettingsUiState.Loading }
        composeRule.onNodeWithTag(SettingsTestTags.LOADING).assertIsDisplayed()
        composeRule.onNodeWithTag(SettingsTestTags.SECTION_CONNECTION).assertDoesNotExist()
        composeRule.onNodeWithTag(SettingsTestTags.BACK).performClick()
        composeRule.runOnIdle { assertEquals(2, backCount) }
    }

    @Test
    fun languageRowDisplaysTheSelectedLanguageAndFallsBackToSystem() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val language = mutableStateOf<String?>(null)
        composeRule.setContent {
            OzeroTheme {
                SettingsScreenContent(
                    state = SettingsUiState.Content(SettingsModel.DEFAULT.copy(uiLocaleTag = language.value)),
                    onBack = {},
                    onIpv6Toggle = {},
                    onAutoStartToggle = {},
                    onManualEngineSelect = {},
                )
            }
        }
        val cases = listOf(
            SettingsModel.LOCALE_RU to R.string.settings_language_ru,
            SettingsModel.LOCALE_EN to R.string.settings_language_en,
            SettingsModel.LOCALE_ZH_CN to R.string.settings_language_zh_cn,
            SettingsModel.LOCALE_ES to R.string.settings_language_es,
            SettingsModel.LOCALE_AR to R.string.settings_language_ar,
            SettingsModel.LOCALE_FR to R.string.settings_language_fr,
            SettingsModel.LOCALE_HI to R.string.settings_language_hi,
            SettingsModel.LOCALE_PT to R.string.settings_language_pt,
            SettingsModel.LOCALE_ID to R.string.settings_language_id,
            SettingsModel.LOCALE_DE to R.string.settings_language_de,
            SettingsModel.LOCALE_JA to R.string.settings_language_ja,
            "unknown" to R.string.settings_language_system,
        )
        composeRule.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex))
            .performScrollToNode(hasTestTag(SettingsTestTags.LANGUAGE_ROW))
        for ((tag, label) in cases) {
            composeRule.runOnIdle { language.value = tag }
            composeRule.onNodeWithTag(SettingsTestTags.LANGUAGE_ROW)
                .assertTextContains(context.getString(label))
        }
    }

    @Test
    fun switchesExposeTheirVisibleTitlesAndCurrentValuesWithoutActivation() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        render(
            SettingsModel.DEFAULT.copy(
                ipv6Enabled = true, autoStart = false, killswitchEnabled = true, alwaysOnBannerDismissed = true,
            ),
        )
        val rows = listOf(
            Triple(SettingsTestTags.IPV6_SWITCH, R.string.settings_ipv6_title, true),
            Triple(SettingsTestTags.AUTO_START_SWITCH, R.string.settings_auto_start_title, false),
            Triple(SettingsTestTags.KILLSWITCH_SWITCH, R.string.settings_killswitch_title, true),
        )
        for ((tag, title, checked) in rows) {
            composeRule.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex))
                .performScrollToNode(hasTestTag(tag))
            val label = context.getString(title)
            composeRule.onNodeWithText(label).assertIsDisplayed()
            val control = composeRule.onNode(isToggleable() and hasAnyAncestor(hasTestTag(tag)))
                .assertIsDisplayed().assertIsEnabled().assertContentDescriptionEquals(label)
            if (checked) control.assertIsOn() else control.assertIsOff()
        }
    }

    @Test
    fun securitySwitchesEmitTheOppositeOfTheirCurrentValues() {
        val changes = mutableListOf<String>()
        render(
            SettingsModel.DEFAULT.copy(autoStart = false, killswitchEnabled = true),
            onAutoStartToggle = { changes += "auto:$it" },
            onKillswitchToggle = { changes += "kill:$it" },
        )

        scrollToSecurity()
        composeRule.onNode(isToggleable() and hasAnyAncestor(hasTestTag(SettingsTestTags.AUTO_START_SWITCH)))
            .performScrollTo().assertIsOff().performClick()
        composeRule.onNode(isToggleable() and hasAnyAncestor(hasTestTag(SettingsTestTags.KILLSWITCH_SWITCH)))
            .performScrollTo().assertIsOn().performClick()

        assertEquals(listOf("auto:true", "kill:false"), changes)
    }

    @Test
    fun networkSwitchDisablesEnabledIpv6() {
        val changes = mutableListOf<Boolean>()
        render(SettingsModel.DEFAULT.copy(ipv6Enabled = true), onIpv6Toggle = { changes += it })

        composeRule.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex))
            .performScrollToNode(hasTestTag(SettingsTestTags.SECTION_NETWORK))
        composeRule.onNode(isToggleable() and hasAnyAncestor(hasTestTag(SettingsTestTags.IPV6_SWITCH)))
            .performScrollTo().assertIsOn().performClick()

        assertEquals(listOf(false), changes)
    }

    @Test
    fun alwaysOnBannerIsShownOnlyForActiveUndismissedKillswitch() {
        val cases = listOf(
            Triple(false, false, false),
            Triple(false, true, false),
            Triple(true, true, false),
            Triple(true, false, true),
        )
        val context = ApplicationProvider.getApplicationContext<Context>()
        val bannerTitle = context.getString(R.string.settings_always_on_banner_title)
        val bannerBody = context.getString(R.string.settings_always_on_banner_body)
        val configureText = context.getString(R.string.settings_always_on_banner_configure)
        val state = mutableStateOf<SettingsUiState>(SettingsUiState.Loading)
        composeRule.setContent {
            OzeroTheme {
                SettingsScreenContent(
                    state = state.value,
                    onBack = {},
                    onIpv6Toggle = {},
                    onAutoStartToggle = {},
                    onManualEngineSelect = {},
                )
            }
        }
        cases.forEach { (killswitch, bannerDismissed, shouldShow) ->
            composeRule.runOnIdle {
                state.value = SettingsUiState.Content(
                    SettingsModel.DEFAULT.copy(
                        killswitchEnabled = killswitch,
                        alwaysOnBannerDismissed = bannerDismissed,
                    ),
                )
            }
            composeRule.waitForIdle()
            scrollToSecurity()
            val titleNode = composeRule.onNodeWithText(bannerTitle)
            if (shouldShow) {
                composeRule.onNodeWithText(bannerTitle).performScrollTo()
                titleNode.assertIsDisplayed()
                composeRule.onNodeWithText(bannerBody).performScrollTo().assertIsDisplayed()
                composeRule.onNodeWithText(configureText).performScrollTo()
                composeRule.onNodeWithText(configureText).assertIsDisplayed()
            } else {
                composeRule.onAllNodesWithText(bannerTitle).assertCountEquals(0)
                composeRule.onAllNodesWithText(bannerBody).assertCountEquals(0)
                composeRule.onAllNodesWithText(configureText).assertCountEquals(0)
            }
        }
    }

    private fun scrollToSecurity() {
        composeRule.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex))
            .performScrollToNode(hasTestTag(SettingsTestTags.SECTION_SECURITY))
        composeRule.onNodeWithTag(SettingsTestTags.SECTION_SECURITY).assertIsDisplayed()
    }

    private fun render(
        model: SettingsModel,
        onIpv6Toggle: (Boolean) -> Unit = {},
        onAutoStartToggle: (Boolean) -> Unit = {},
        onKillswitchToggle: (Boolean) -> Unit = {},
    ) {
        composeRule.setContent {
            OzeroTheme {
                SettingsScreenContent(
                    state = SettingsUiState.Content(model),
                    onBack = {},
                    onIpv6Toggle = onIpv6Toggle,
                    onAutoStartToggle = onAutoStartToggle,
                    onKillswitchToggle = onKillswitchToggle,
                    onManualEngineSelect = {},
                )
            }
        }
    }
}
