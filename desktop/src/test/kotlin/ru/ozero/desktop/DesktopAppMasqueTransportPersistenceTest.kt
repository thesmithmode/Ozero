package ru.ozero.desktop

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.ScrollState
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.filterToOne
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.runComposeUiTest
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.engines.masque.MasqueProfile
import ru.ozero.desktop.engines.masque.MasqueTransport
import ru.ozero.desktop.settings.DesktopEngineOption
import ru.ozero.desktop.settings.DesktopMasqueProfileStore
import ru.ozero.desktop.settings.DesktopMasqueSettings
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopUserPreferences

@OptIn(ExperimentalTestApi::class)
class DesktopAppMasqueTransportPersistenceTest {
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
    fun `transport draft is discarded and explicit apply persists in Auto`() {
        val store = DesktopPreferencesStore()
        store.save(DesktopUserPreferences(manualEngineId = null, warpTransportId = "WARP"))

        DesktopAppTestFixture(home).use { fixture ->
            runComposeUiTest {
                mainClock.autoAdvance = false
                val scroll = LazyListState()
                setContent { fixture.Content(settingsScrollState = scroll) }
                settle()
                openMasqueSettings(scroll)
                onNodeWithTag("warp_transport_apply").assertIsEnabled()
                assertEquals("WARP", store.load().warpTransportId)
                onNodeWithContentDescription("Назад").assertIsDisplayed().performClick()
                settle()
                assertEquals("WARP", store.load().warpTransportId)

                scrollSettingsPageToTarget(scroll, DesktopSettingsNavTestTags.WARP)
                onNodeWithTag(DesktopSettingsNavTestTags.WARP).performClick()
                settle()
                onNodeWithTag("warp_transport_awg").assertIsSelected()
                onNodeWithTag("warp_transport_apply").assertIsNotEnabled()
                onNodeWithTag("warp_transport_masque").performClick()
                settle()
                onNodeWithTag("warp_transport_apply").assertIsEnabled().performClick()
                settle()
                onNodeWithTag("warp_transport_apply").assertIsNotEnabled()
                assertEquals(null, store.load().manualEngineId)
                assertEquals("MASQUE", store.load().warpTransportId)
                onNodeWithContentDescription("Назад").assertIsDisplayed().performClick()
                settle()
                onNodeWithContentDescription("Назад").assertIsDisplayed().performClick()
                settle()
                onNodeWithText("Отключено").assertIsDisplayed()
            }
        }

        DesktopAppTestFixture(home).use { fixture ->
            runComposeUiTest {
                mainClock.autoAdvance = false
                val scroll = LazyListState()
                setContent { fixture.Content(settingsScrollState = scroll) }
                settle()
                openWarpSettings(scroll)
                onNodeWithTag("warp_transport_masque").assertIsDisplayed().assertIsSelected()
                onNodeWithTag("warp_transport_apply").assertIsNotEnabled()
                val saved = store.load()
                assertEquals(null, saved.manualEngineId)
                assertEquals(DesktopEngineOption.MASQUE.name, saved.effectiveManualEngineId("WARP"))
            }
        }
    }

    @Test
    @Timeout(value = 300, unit = TimeUnit.SECONDS)
    fun `MASQUE transport failure retains HTTP3 and retry persists HTTP2`() {
        DesktopPreferencesStore().save(DesktopUserPreferences())
        val profile = MasqueProfile.parse(MASQUE_PROFILE_JSON)
        val profileStore = DesktopMasqueProfileStore()
        val initial = DesktopMasqueSettings(profile, MasqueTransport.H3)
        profileStore.save(initial)
        val profileFile = DesktopPaths.current.masqueProfile()
        val displacedProfileFile = profileFile.resolveSibling("${profileFile.fileName}.saved")

        DesktopAppTestFixture(home).use { fixture ->
            runComposeUiTest {
                mainClock.autoAdvance = false
                val settingsScroll = LazyListState()
                val masqueScroll = ScrollState(0)
                setContent {
                    fixture.Content(
                        settingsScrollState = settingsScroll,
                        masqueSettingsScrollState = masqueScroll,
                    )
                }
                settle()
                openMasqueSettings(settingsScroll)
                onAllNodesWithText("HTTP/3").filterToOne(isSelectable()).assertIsSelected()

                Files.move(profileFile, displacedProfileFile)
                try {
                    Files.createDirectory(profileFile)
                    Files.writeString(profileFile.resolve("blocker"), "prevent replacement")
                    onAllNodesWithText("HTTP/2").filterToOne(isSelectable()).performClick()
                    settle()
                    onNodeWithText("Не удалось сохранить транспорт MASQUE.").assertIsDisplayed()
                    onAllNodesWithText("HTTP/3").filterToOne(isSelectable()).assertIsSelected()
                    onAllNodesWithText("HTTP/2").filterToOne(isSelectable()).assertIsNotSelected()
                    assertProfileStored(DesktopMasqueProfileStore(displacedProfileFile), initial)

                    Files.delete(profileFile.resolve("blocker"))
                    Files.delete(profileFile)
                    Files.move(displacedProfileFile, profileFile)
                    onAllNodesWithText("HTTP/2").filterToOne(isSelectable()).performClick()
                    settle()
                    onAllNodesWithText("HTTP/2").filterToOne(isSelectable()).assertIsSelected()
                    onAllNodesWithText("HTTP/3").filterToOne(isSelectable()).assertIsNotSelected()
                    assertEquals(
                        0,
                        onAllNodesWithText("Не удалось сохранить транспорт MASQUE.")
                            .fetchSemanticsNodes().size
                    )
                    assertProfileStored(profileStore, DesktopMasqueSettings(profile, MasqueTransport.H2))
                } finally {
                    if (Files.exists(displacedProfileFile)) {
                        Files.deleteIfExists(profileFile.resolve("blocker"))
                        Files.deleteIfExists(profileFile)
                        Files.move(displacedProfileFile, profileFile)
                    }
                }
            }
        }

        DesktopAppTestFixture(home).use { fixture ->
            runComposeUiTest {
                mainClock.autoAdvance = false
                val settingsScroll = LazyListState()
                val masqueScroll = ScrollState(0)
                setContent {
                    fixture.Content(
                        settingsScrollState = settingsScroll,
                        masqueSettingsScrollState = masqueScroll,
                    )
                }
                settle()
                openMasqueSettings(settingsScroll)
                onAllNodesWithText("HTTP/2").filterToOne(isSelectable()).assertIsSelected()
                onNodeWithText("Профиль зарегистрирован").assertIsDisplayed()
                assertProfileStored(profileStore, DesktopMasqueSettings(profile, MasqueTransport.H2))
            }
        }
    }

    private fun ComposeUiTest.openWarpSettings(settingsScroll: LazyListState) {
        onAllNodesWithText("Настройки").filterToOne(hasClickAction())
            .performSemanticsAction(SemanticsActions.OnClick)
        settle()
        scrollSettingsPageToTarget(settingsScroll, DesktopSettingsNavTestTags.WARP)
        onNodeWithTag(DesktopSettingsNavTestTags.WARP).assertIsDisplayed()
            .performSemanticsAction(SemanticsActions.OnClick)
        settle()
    }

    private fun ComposeUiTest.openMasqueSettings(settingsScroll: LazyListState) {
        openWarpSettings(settingsScroll)
        onNodeWithTag("warp_transport_masque").performClick()
        settle()
        onNodeWithTag("warp_transport_masque").assertIsSelected()
    }

    private fun ComposeUiTest.settle() {
        mainClock.advanceTimeBy(600)
        waitForIdle()
    }

    private fun assertProfileStored(store: DesktopMasqueProfileStore, expected: DesktopMasqueSettings) {
        val saved = store.load()
        assertEquals(expected.transport, saved.transport)
        assertEquals(expected.profile?.exportJson(), saved.profile?.exportJson())
    }

    private companion object {
        const val MASQUE_PROFILE_JSON =
            """{"private_key":"synthetic-private-key","endpoint_pub_key":"synthetic-public-key",""" +
                """"endpoint_v4":"192.0.2.1","ipv4":"172.16.0.2",""" +
                """"ipv6":"2001:db8::2","id":"synthetic-account","access_token":"synthetic-access-token"}"""
    }
}
