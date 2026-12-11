package ru.ozero.desktop

import androidx.compose.foundation.ScrollState
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.filterToOne
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.semantics.SemanticsActions
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.settings.DesktopAppMode
import ru.ozero.desktop.settings.DESKTOP_SUBSCRIPTION_REMOVE_TEST_TAG_PREFIX
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopSubscriptionGroup
import ru.ozero.desktop.settings.DesktopSubscriptionProfile
import ru.ozero.desktop.settings.DesktopSubscriptionStore
import ru.ozero.desktop.settings.DesktopUserPreferences

@OptIn(ExperimentalTestApi::class)
class DesktopAppSubscriptionRemovalTest {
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
    fun `removing selected subscription clears saved profile and prevents stale reconnect`() {
        val groupId = DesktopSubscriptionStore.newGroupId()
        val profileJson = """
            {"inbounds":[{"type":"socks","listen":"127.0.0.1","listen_port":10818}],
             "outbounds":[{"type":"vless","server":"node.example","server_port":443,
             "uuid":"00000000-0000-4000-8000-000000000000"}]}
        """.trimIndent()
        val profile = DesktopSubscriptionProfile(
            id = DesktopSubscriptionStore.profileId(groupId, profileJson),
            name = "Cached primary",
            profileJson = profileJson,
        )
        DesktopSubscriptionStore().save(
            listOf(
                DesktopSubscriptionGroup(
                    id = groupId,
                    name = "Cached local source",
                    url = "http://127.0.0.1:1/subscription",
                    autoUpdate = false,
                    lastUpdated = 1,
                    serverCount = 1,
                    profiles = listOf(profile),
                ),
            ),
        )
        val preferencesStore = DesktopPreferencesStore()
        preferencesStore.save(
            DesktopUserPreferences(
                appMode = DesktopAppMode.EXPERT,
                    lastEngineId = "singbox",
                manualEngineId = "SINGBOX",
                selectedServerId = "sb-${profile.id}",
            ),
        )

        DesktopAppTestFixture(home).use { fixture ->
            runComposeUiTest {
                mainClock.autoAdvance = false
                val settingsScroll = ScrollState(0)
                val singboxScroll = ScrollState(0)
                setContent {
                    fixture.Content(
                        settingsScrollState = settingsScroll,
                        singboxSettingsScrollState = singboxScroll,
                    )
                }
                settle()
                openSingboxSettings(settingsScroll)
                scrollToEnd(singboxScroll)
                onNodeWithText("Cached primary").assertIsDisplayed()

                val subscriptionRemoveTag = "$DESKTOP_SUBSCRIPTION_REMOVE_TEST_TAG_PREFIX$groupId"
                onNodeWithTag(subscriptionRemoveTag)
                    .performSemanticsAction(SemanticsActions.OnClick)
                settle()
                onNodeWithText("Удалить подписку?").assertIsDisplayed()
                onAllNodesWithText("Удалить")[1].performClick()
                settle()

                assertEquals("singbox", preferencesStore.load().lastEngineId)
                assertEquals(null, preferencesStore.load().selectedServerId)
                assertEquals(emptyList<DesktopSubscriptionGroup>(), DesktopSubscriptionStore().load())

                onNodeWithContentDescription("Назад").performClick()
                settle()
                onNodeWithContentDescription("Назад").performClick()
                settle()
                onNodeWithContentDescription("Подключить VPN").assertIsEnabled().performClick()
                settle()
                onNodeWithText("Подробнее").performClick()
                settle()
                onNodeWithTag(HOME_ERROR_DETAILS_MESSAGE_TEST_TAG).assertTextEquals(
                    "Импортируйте или выберите профиль Sing-box в его настройках.",
                )
            }
        }
    }

    private fun ComposeUiTest.openSingboxSettings(settingsScroll: ScrollState) {
        onAllNodesWithText("Настройки").filterToOne(hasClickAction())
            .performSemanticsAction(SemanticsActions.OnClick)
        settle()
        scrollSettingsPageToTarget(settingsScroll, DesktopSettingsNavTestTags.SINGBOX)
        onNodeWithTag(DesktopSettingsNavTestTags.SINGBOX)
            .assertIsDisplayed().performSemanticsAction(SemanticsActions.OnClick)
        settle()
    }

    private fun ComposeUiTest.settle() {
        mainClock.advanceTimeBy(600)
        waitForIdle()
    }

    private fun ComposeUiTest.scrollToEnd(scrollState: ScrollState) {
        mainClock.advanceTimeBy(100)
        runOnIdle { scrollState.dispatchRawDelta(scrollState.maxValue.toFloat()) }
        mainClock.advanceTimeBy(100)
    }
}
