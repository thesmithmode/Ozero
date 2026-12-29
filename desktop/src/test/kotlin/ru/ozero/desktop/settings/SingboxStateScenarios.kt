package ru.ozero.desktop.settings

import androidx.compose.runtime.MutableState
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import java.util.Locale
import org.junit.jupiter.api.Assertions.assertEquals
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.saveComparisonScreenshot

@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.checkMissingChain(
    chainProfiles: MutableState<List<String>>,
    viewport: SemanticsNodeInteraction,
) {
    chainProfiles.value = listOf("missing", "berlin", "tokyo")
    onNodeWithText("Paris").assertIsDisplayed()
    onNodeWithTag("desktop-singbox-chain-missing-down").assertIsNotEnabled()
    onNodeWithTag("desktop-singbox-chain-missing-remove").assertIsDisplayed()
    onNodeWithText("Unavailable node 1").assertDoesNotExist()
    onAllNodesWithText("Berlin").assertCountEquals(2)
    onNodeWithTag("desktop-singbox-chain-tokyo-remove").assertIsDisplayed()
    onNodeWithTag("desktop-singbox-chain-berlin-up").assertIsNotEnabled()
    onNodeWithTag("desktop-singbox-chain-berlin-down").assertIsNotEnabled()
    onNodeWithTag("desktop-singbox-chain-tokyo-up").assertIsNotEnabled()
    saveComparisonScreenshot(viewport, "singbox-missing-chain-360.png")
    chainProfiles.value = listOf("berlin", "tokyo")
}

@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.checkPinnedProfile(pinnedProfile: MutableState<String?>, actions: MutableList<String>) {
    pinnedProfile.value = "primary"
    onNodeWithTag("singbox-profile-menu-primary").assertIsDisplayed().performClick()
    val unpin = onNode(hasText("Unpin") and hasClickAction()).assertIsDisplayed()
    saveSingboxStateScreenshot(onNode(isPopup()), "pinned-menu")
    unpin.performClick()
    assertEquals(listOf("pin:primary:false"), actions)
    actions.clear()
}

@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.checkMissingPinnedProfile(
    pinnedProfile: MutableState<String?>,
    actions: MutableList<String>,
) {
    pinnedProfile.value = "missing"
    onNodeWithTag("singbox_advanced_settings_button").performClick()
    onNodeWithTag("singbox_advanced_more_button").performClick()
    onNode(hasText("Local profile") and hasClickAction()).assertDoesNotExist()
    onNode(hasText("Status") and hasClickAction()).assertDoesNotExist()
    val unpin = onNode(hasText("Unpin") and hasClickAction()).assertIsDisplayed()
    saveSingboxStateScreenshot(onNode(isPopup()), "missing-pin-menu")
    unpin.performClick()
    assertEquals(listOf("unpin-missing:missing"), actions)
    actions.clear()
    onNodeWithTag("singbox_advanced_back").performClick()
    pinnedProfile.value = null
}

@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.checkDesktopDialogs(
    localProfile: MutableState<SingboxDesktopProfile?>,
    diagnostic: MutableState<String?>,
    importError: MutableState<String?>,
) {
    localProfile.value = SingboxDesktopProfile.parse(
        """{"inbounds":[{"type":"socks","listen":"127.0.0.1","listen_port":10818}],""" +
            """"outbounds":[{"type":"vless","server":"saved.example","server_port":443,""" +
            """"uuid":"00000000-0000-4000-8000-000000000000"}]}""",
    )
    onNodeWithTag("singbox_advanced_settings_button").performClick()
    onNodeWithTag("singbox_advanced_more_button").performClick()
    onNode(hasText("Status") and hasClickAction()).assertDoesNotExist()
    onNode(hasText("Local profile") and hasClickAction()).assertIsDisplayed().performClick()
    onNode(isDialog()).assertIsDisplayed()
    onNodeWithText("Local profile").assertIsDisplayed()
    onNodeWithTag("desktop-singbox-profile-actions").assertIsDisplayed()
    saveSingboxStateScreenshot(onNode(isDialog()), "local-profile-dialog")
    onNodeWithText("Cancel").performClick()
    localProfile.value = null
    diagnostic.value = "Refresh failed"
    onNodeWithTag("singbox_advanced_more_button").performClick()
    onNode(hasText("Local profile") and hasClickAction()).assertDoesNotExist()
    onNode(hasText("Status") and hasClickAction()).assertIsDisplayed().performClick()
    onNode(isDialog()).assertIsDisplayed()
    onNodeWithText("Status").assertIsDisplayed()
    onNodeWithText("Refresh failed").assertIsDisplayed()
    saveSingboxStateScreenshot(onNode(isDialog()), "status-dialog")
    onNodeWithText("Cancel").performClick()
    diagnostic.value = null
    importError.value = "Import failed"
    onNodeWithTag("singbox_advanced_more_button").performClick()
    onNode(hasText("Status") and hasClickAction()).assertDoesNotExist()
    onNode(hasText("Local profile") and hasClickAction()).assertIsDisplayed().performClick()
    onNodeWithText("Import failed").assertIsDisplayed()
    onNodeWithText("Cancel").performClick()
    onNodeWithTag("singbox_advanced_back").performClick()
    importError.value = null
}

@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.checkExcludedCountry(
    excludedCountries: MutableState<Map<String, Set<String>>>,
    actions: MutableList<String>,
) {
    val previousLocale = Locale.getDefault(Locale.Category.DISPLAY)
    try {
        Locale.setDefault(Locale.Category.DISPLAY, Locale.ENGLISH)
        excludedCountries.value = mapOf("fixture" to setOf("DE"))
        onNodeWithTag("singbox-group-menu-fixture").assertIsDisplayed().performClick()
        onNodeWithText("Exclude countries").performClick()
        onNodeWithTag("singbox-country-DE").assertIsOn().assertIsDisplayed()
        onNodeWithText("Save").assertIsDisplayed()
        onNodeWithText("Cancel").assertIsDisplayed()
        saveSingboxStateScreenshot(onNode(isDialog()), "country-excluded-dialog")
        onNodeWithText("Cancel").performClick()
        assertEquals(emptyList<String>(), actions)
        onNodeWithTag("singbox-group-menu-fixture").performClick()
        onNodeWithText("Exclude countries").performClick()
        onNodeWithTag("singbox-country-DE").assertIsOn().assertIsDisplayed()
        onNodeWithText("Save").performClick()
        assertEquals(listOf("countries:fixture:[DE]"), actions)
        actions.clear()
        excludedCountries.value = emptyMap()
    } finally {
        Locale.setDefault(Locale.Category.DISPLAY, previousLocale)
    }
}
