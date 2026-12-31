package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.app.ui.settings.engines.SingboxChainComparisonFixture
import ru.ozero.app.ui.settings.engines.SingboxConfirmDialog
import ru.ozero.app.ui.settings.engines.SingboxSelectionComparisonFixture
import ru.ozero.app.ui.settings.engines.SingboxSubscriptionFieldsComparisonFixture
import ru.ozero.app.ui.settings.engines.checkAutomaticGroup
import ru.ozero.app.ui.settings.engines.checkSingboxToolbar
import ru.ozero.app.ui.settings.engines.selectAutomaticGroup
import ru.ozero.desktop.OzeroDesktopPalette
import ru.ozero.desktop.OzeroDesktopTheme
import ru.ozero.desktop.SINGBOX_AUTOMATIC_SELECTION_ID
import ru.ozero.desktop.SINGBOX_PROFILE_ID_PREFIX
import ru.ozero.desktop.engines.singbox.SingboxDesktopConnection
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.saveComparisonScreenshot
import ru.ozero.desktop.vpn.core.DesktopVpnController

private fun screenshotImportInputs(profile: SingboxDesktopProfile?, error: String?) = SingboxImportInputs(
    profile = profile,
    profileId = profile?.let { "local" },
    savedProfileId = null,
    importError = error,
    preferencesError = null,
)

@OptIn(ExperimentalTestApi::class)
class SingboxSelectionComparisonScreenshotTest {
    @Test
    fun sharedConfirmationAt360Dp() = runComposeUiTest {
        var confirmed = 0
        var dismissed = 0
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(360.dp, 720.dp)) {
                    SingboxConfirmDialog(
                        title = "Remove subscription?",
                        message = "The source and its saved servers will be removed.",
                        confirmLabel = "Remove",
                        cancelLabel = "Cancel",
                        onConfirm = { confirmed++ },
                        onDismiss = { dismissed++ },
                        modifier = Modifier.width(360.dp).testTag("singbox_confirm_dialog"),
                    )
                }
            }
        }
        val dialog = onNodeWithTag("singbox_confirm_dialog").assertIsDisplayed()
        val bounds = dialog.getUnclippedBoundsInRoot()
        assertEquals(360.dp, bounds.right - bounds.left)
        saveComparisonScreenshot(dialog, "singbox-confirm-dialog-360.png")
        onNodeWithText("Cancel").performClick()
        assertEquals(1, dismissed)
        assertEquals(0, confirmed)
        onNodeWithText("Remove").performClick()
        assertEquals(1, confirmed)
    }

    @Test
    fun sharedSubscriptionFieldsAt360Dp() = runComposeUiTest {
        val name = mutableStateOf("")
        val url = mutableStateOf("")
        setContent { OzeroDesktopTheme { SingboxSubscriptionFieldsComparisonFixture(name, url) } }
        val viewport = onNodeWithTag("singbox_fields_viewport").assertIsDisplayed()
        assertEquals(360.dp, viewport.getUnclippedBoundsInRoot().right - viewport.getUnclippedBoundsInRoot().left)
        saveComparisonScreenshot(viewport, "singbox-subscription-fields-360.png")
        onNodeWithTag("singbox_fixture_name").performTextInput("Example")
        onNodeWithTag("singbox_fixture_url").performTextInput("https://example.org/sub")
        assertEquals("Example", name.value)
        assertEquals("https://example.org/sub", url.value)
    }

    @Test
    fun sharedChainAt360Dp() = runComposeUiTest {
        val order = mutableStateOf(listOf("Berlin", "Tokyo"))
        setContent { OzeroDesktopTheme(languageTag = "en") { SingboxChainComparisonFixture(order) } }
        onNodeWithTag("singbox_chain_viewport").assertIsDisplayed()
        onNodeWithText(
            "The first profile is closest to the internet. " +
                "The selected sing-box server connects through this chain.",
        ).assertDoesNotExist()
        onNodeWithTag("chain-Berlin-down").performClick()
        assertEquals(listOf("Tokyo", "Berlin"), order.value)
    }

    @Test
    fun actualDesktopScreenWithChainAt360Dp() = runDesktopComposeUiTest(width = 360, height = 720) {
        val chainEnabled = mutableStateOf(false)
        val automaticGroup = mutableStateOf<String?>(null)
        val chainProfiles = mutableStateOf(listOf("berlin", "tokyo"))
        val pinnedProfile = mutableStateOf<String?>(null)
        val localProfile = mutableStateOf<SingboxDesktopProfile?>(null)
        val diagnostic = mutableStateOf<String?>(null)
        val importError = mutableStateOf<String?>(null)
        val advanced = mutableStateOf(false)
        val excludedCountries = mutableStateOf<Map<String, Set<String>>>(emptyMap())
        val actions = mutableListOf<String>()
        val group = desktopChainFixture()
        setContent {
            OzeroDesktopTheme(languageTag = "en") {
                Surface(
                    modifier = Modifier.size(360.dp, 720.dp).testTag("singbox_desktop_screen"),
                    color = OzeroDesktopPalette.Bg0,
                ) {
                    SingboxProfileSettingsScreen(
                        modifier = Modifier.fillMaxSize(),
                        advanced = advanced.value,
                        navigation = SingboxNavigationActions(
                            onOpenAdvanced = { advanced.value = true },
                            onAdvancedBack = { advanced.value = false },
                        ),
                        importInputs = screenshotImportInputs(localProfile.value, importError.value),
                        connectionSnapshot = SingboxDesktopConnection.Snapshot(
                            DesktopVpnController.State.STOPPED, false, false, null,
                        ),
                        subscriptionState = SingboxSubscriptionState(
                            subscriptions = listOf(group), subscriptionError = diagnostic.value,
                        ),
                        selection = SingboxSubscriptionSelection(
                            selectedSubscriptionProfileId = if (pinnedProfile.value == "missing") {
                                "missing"
                            } else if (automaticGroup.value == null) {
                                "primary"
                            } else {
                                SINGBOX_AUTOMATIC_SELECTION_ID.removePrefix(SINGBOX_PROFILE_ID_PREFIX)
                            },
                            automaticSelected = automaticGroup.value != null,
                            autoGroupId = automaticGroup.value,
                            onSelectAutoGroup = {
                                actions += "auto:$it"
                                automaticGroup.value = it
                            },
                            onPinProfile = { profile, enabled -> actions += "pin:${profile.id}:$enabled" },
                            onUnpinMissingProfile = { actions += "unpin-missing:$it" },
                            onSelectSubscriptionProfile = { actions += "manual:${it.id}" },
                            chainProfileIds = chainProfiles.value,
                            pinnedProfileId = pinnedProfile.value,
                            excludedCountriesByGroup = excludedCountries.value,
                            onSetExcludedCountries = { id, countries, done ->
                                actions += "countries:$id:${countries.sorted()}"
                                done(true)
                            },
                            byeDpiChainEnabled = chainEnabled.value,
                            byeDpiChainAvailable = true,
                            onByeDpiChainChange = { chainEnabled.value = it },
                        ),
                        onImport = { false },
                        onSaveSelection = {},
                    )
                }
            }
        }
        assertSingboxViewport()
        val viewport = onNodeWithTag("singbox_desktop_screen").assertIsDisplayed()
        checkDesktopChainAndPins(group.id, chainProfiles, pinnedProfile, actions, viewport)
        checkDesktopDialogs(localProfile, diagnostic, importError)
        toggleSingboxGroup(group.id)
        checkExcludedCountry(excludedCountries, actions)
        checkByeDpiChainEnabled(chainEnabled)
        saveComparisonScreenshot(viewport, "singbox-chain-enabled-360.png")
        selectAutomaticGroup(group.id, "primary")
        assertEquals(listOf("pin:primary:true", "auto:fixture"), actions)
        checkAutomaticGroup(group.id)
        saveComparisonScreenshot(viewport, "singbox-group-auto-360.png")
    }

    private fun ComposeUiTest.checkDesktopChainAndPins(
        groupId: String,
        chainProfiles: MutableState<List<String>>,
        pinnedProfile: MutableState<String?>,
        actions: MutableList<String>,
        viewport: SemanticsNodeInteraction,
    ) {
        checkDesktopChainInitialState(groupId, viewport)
        saveComparisonScreenshot(viewport, "singbox-scrolled-360.png")
        checkMissingChain(chainProfiles, viewport)
        checkPinnedProfile(pinnedProfile, actions)
        checkMissingPinnedProfile(pinnedProfile, actions)
    }

    private fun ComposeUiTest.checkByeDpiChainEnabled(enabled: MutableState<Boolean>) {
        onNodeWithTag("singbox_bye_dpi_chain").performClick()
        assertEquals(true, enabled.value)
    }

    private fun desktopChainFixture() = DesktopSubscriptionGroup(
        id = "fixture",
        name = "Fixture subscription",
        url = "https://example.org/sub",
        unavailableChainNames = mapOf("missing" to "Paris"),
        profiles = listOf(
            DesktopSubscriptionProfile("primary", "Primary", "{}"),
            DesktopSubscriptionProfile("berlin", "Berlin", "{}"),
            DesktopSubscriptionProfile("tokyo", "Tokyo", "{}"),
        ),
    )

    private fun ComposeUiTest.checkDesktopChainInitialState(groupId: String, viewport: SemanticsNodeInteraction) {
        onNodeWithText("Sing-box").assertIsDisplayed()
        onNodeWithText(
            "Connects to the server with lowest ping, switches automatically when latency degrades",
        ).assertDoesNotExist()
        onNodeWithText("Sing-box → ByeDPI").assertIsDisplayed()
        onNodeWithText("Fixture subscription").assertIsDisplayed()
        toggleSingboxGroup(groupId)
        onNodeWithTag("singbox_auto_mode_item").assertIsDisplayed()
        saveComparisonScreenshot(viewport, "singbox-screen-360.png")
        onNodeWithTag(DESKTOP_SINGBOX_SETTINGS_SCROLL_TEST_TAG).performScrollToKey("chain")
        onNode(hasText("Berlin") and !hasClickAction()).assertIsDisplayed()
        onNodeWithTag("desktop-singbox-chain-berlin-down").assertIsDisplayed()
        onNodeWithTag(DESKTOP_SINGBOX_SETTINGS_SCROLL_TEST_TAG).performScrollToKey("profile:$groupId:primary")
        onNodeWithTag("desktop-subscription-profile-fixture:primary").assertIsSelected()
        onNodeWithTag(DESKTOP_SINGBOX_SETTINGS_SCROLL_TEST_TAG).performScrollToKey("profile:$groupId:berlin")
        onNodeWithTag("desktop-subscription-profile-fixture:berlin").assert(hasText("Berlin")).assertIsDisplayed()
        onNodeWithTag(DESKTOP_SINGBOX_SETTINGS_SCROLL_TEST_TAG).performScrollToKey("chain")
        saveComparisonScreenshot(viewport, "singbox-toolbar-check-360.png")
        checkSingboxToolbar()
    }

    @Test
    fun sharedSelectionAt360Dp() = runComposeUiTest {
        val automatic = mutableStateOf(true)
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(360.dp, 600.dp).testTag("singbox_comparison_viewport")) {
                    SingboxSelectionComparisonFixture(automatic.value) { automatic.value = it }
                }
            }
        }
        val viewport = onNodeWithTag("singbox_comparison_viewport").assertIsDisplayed()
        val bounds = viewport.getUnclippedBoundsInRoot()
        assertEquals(360.dp, bounds.right - bounds.left)
        saveComparisonScreenshot(viewport, "singbox-selection-360.png")
        onNodeWithText("sing-box chain").assertIsDisplayed()
        onNodeWithText("No chain configured").assertIsDisplayed()
        onNodeWithTag("comparison_auto").assertIsSelected()
        onNodeWithTag("comparison_profile").performClick().assertIsSelected()
        assertEquals(false, automatic.value)
        onNodeWithTag("comparison_sort").performClick().assertIsSelected()
        onNodeWithTag("comparison_subscription").performClick()
        onNodeWithTag("comparison_profile").assertDoesNotExist()
    }
}
