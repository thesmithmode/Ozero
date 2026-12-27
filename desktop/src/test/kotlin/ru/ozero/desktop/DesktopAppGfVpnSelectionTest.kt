package ru.ozero.desktop

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.filterToOne
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.runComposeUiTest
import java.nio.file.Path
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.engines.gfvpn.GfVpnShareLinks
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Settings
import ru.ozero.desktop.settings.DESKTOP_GFVPN_NODE_TEST_TAG_PREFIX
import ru.ozero.desktop.settings.DESKTOP_GFVPN_SETTINGS_SCROLL_TEST_TAG
import ru.ozero.desktop.settings.DesktopGfVpnSettingsStore
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopUserPreferences

@OptIn(ExperimentalTestApi::class)
class DesktopAppGfVpnSelectionTest {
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
    fun `settings opens writable current catalogue and selection survives restart without changing legacy choice`() {
        verifyRestart("Fixture", country = null)
    }

    @Test
    fun `QA is Qatar and its exact server survives restart via the country dropdown`() {
        verifyRestart("QA", country = "QA")
    }

    private fun verifyRestart(label: String, country: String?) {
        val link = "vless://b831381d-6324-4d53-ad4f-8cda48b30811@127.0.0.1:9#$label"
        val node = GfVpnShareLinks.parse(link)
        assertEquals(country, node.country)
        val store = DesktopGfVpnSettingsStore()
        store.save(GfVpnV2Settings(manualLinks = link))
        val prefs = DesktopPreferencesStore()
        prefs.save(DesktopUserPreferences(lastEngineId = "gfvpn", selectedServerId = "DE7"))
        repeat(2) { pass ->
            DesktopAppTestFixture(home).use { fixture ->
                runComposeUiTest {
                    mainClock.autoAdvance = false
                    val overviewScrollState = LazyListState()
                    setContent { fixture.Content(settingsScrollState = overviewScrollState) }
                    settle()
                    if (pass == 0) {
                        runOnIdle { fixture.navigationState.openSettingsTab(DesktopTab.Servers) }
                        settle()
                    } else {
                        openGfVpnSettings(overviewScrollState)
                    }
                    val autoTag = DESKTOP_GFVPN_NODE_TEST_TAG_PREFIX + "auto"
                    val choiceTag = DESKTOP_GFVPN_NODE_TEST_TAG_PREFIX + node.key
                    if (pass == 0) {
                        scrollGfVpnToKey("gfvpn-overview")
                        onNodeWithTag(autoTag).assertIsSelected()
                    }
                    if (country == null) {
                        scrollGfVpnToKey("node:" + node.key)
                        val choice = onNodeWithTag(choiceTag).assertIsDisplayed()
                        if (pass == 0) {
                            choice.performSemanticsAction(SemanticsActions.OnClick)
                            settle()
                        }
                        choice.assertIsSelected()
                    } else {
                        verifyCountryChoice(country, choiceTag, label, pass == 0)
                    }
                    assertEquals(node.key, store.load().selection)
                    assertEquals("DE7", prefs.load().selectedServerId)
                }
            }
        }
    }

    private fun ComposeUiTest.verifyCountryChoice(
        country: String,
        choiceTag: String,
        label: String,
        firstRun: Boolean,
    ) {
        scrollGfVpnToKey("country:$country")
        val group = onNodeWithTag(DESKTOP_GFVPN_NODE_TEST_TAG_PREFIX + "country:$country").assertIsDisplayed()
        if (firstRun) {
            group.performSemanticsAction(SemanticsActions.OnClick)
            settle()
        }
        group.assertIsSelected()
        scrollGfVpnToKey("country-menu:$country")
        if (firstRun) {
            onNodeWithText("Любой сервер группы").assertIsDisplayed().performSemanticsAction(SemanticsActions.OnClick)
            settle()
            onNodeWithTag(choiceTag).assertIsDisplayed().performSemanticsAction(SemanticsActions.OnClick)
            settle()
        }
        // A popup can remain in semantics while its exit animation starts on the manual clock.
        waitUntil(timeoutMillis = 5_000) {
            mainClock.advanceTimeBy(16)
            onAllNodesWithTag(choiceTag).fetchSemanticsNodes().isEmpty()
        }
        onNodeWithTag(choiceTag).assertDoesNotExist()
        // The closed button displays the exact selection, including after recreating the app.
        val button = hasText("$label · vless") and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button)
        onNode(button).assertIsDisplayed()
    }

    private fun ComposeUiTest.scrollGfVpnToKey(key: String) {
        // Keep the app's repeating animations on the manual clock, including during lazy layout.
        val list = onNodeWithTag(DESKTOP_GFVPN_SETTINGS_SCROLL_TEST_TAG)
        val indexForKey = list.fetchSemanticsNode().config[SemanticsProperties.IndexForKey]
        val index = runOnIdle { indexForKey(key) }
        assertTrue(index >= 0, "Missing gfVPN row: $key")
        list.performSemanticsAction(SemanticsActions.ScrollToIndex) { scroll -> assertTrue(scroll(index)) }
        settle()
    }

    private fun ComposeUiTest.openGfVpnSettings(overviewScrollState: LazyListState) {
        onAllNodesWithText("Настройки").filterToOne(hasClickAction() and isSelectable())
            .performSemanticsAction(SemanticsActions.OnClick)
        settle()
        scrollSettingsPageToTarget(overviewScrollState, "settings_gfvpn_row")
        onNodeWithTag("settings_gfvpn_row")
            .performSemanticsAction(SemanticsActions.OnClick)
        settle()
        onNodeWithText("gfVPN").assertIsDisplayed()
        onNodeWithTag(DESKTOP_GFVPN_SETTINGS_SCROLL_TEST_TAG).assertIsDisplayed()
    }

    private fun ComposeUiTest.settle() {
        mainClock.advanceTimeBy(600)
        waitForIdle()
    }
}
