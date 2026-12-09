package ru.ozero.desktop

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.filterToOne
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.runComposeUiTest
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.engines.warp.DesktopWarpProfile
import ru.ozero.desktop.engines.warp.DesktopWarpProfileResult
import ru.ozero.desktop.settings.DesktopAppMode
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopUserPreferences
import ru.ozero.desktop.settings.DesktopWarpProfileSlot
import ru.ozero.desktop.settings.DesktopWarpProfileStore

@OptIn(ExperimentalTestApi::class)
class DesktopAppWarpProfileLifecycleTest {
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
    fun `WARP profile lifecycle persists selection cancellation fallback and final deletion`() {
        val first = profileSlot("Home WARP", "198.51.100.11:2408")
        val second = profileSlot("Travel WARP", "198.51.100.12:2408")
        val profileStore = DesktopWarpProfileStore()
        profileStore.save(listOf(first, second))
        val preferencesStore = DesktopPreferencesStore()
        preferencesStore.save(
            DesktopUserPreferences(
                appMode = DesktopAppMode.EXPERT,
                lastEngineId = "warp",
                selectedServerId = "warp-profile-${first.id}",
            ),
        )

        DesktopAppTestFixture(home).use { fixture ->
            runComposeUiTest {
                mainClock.autoAdvance = false
                setContent { fixture.Content() }
                settle()
                openWarpSettings()
                assertWarpSelection("Home WARP")

                scrollTo(onAllNodesWithText("Travel WARP").filterToOne(isSelectable()))
                    .performSemanticsAction(SemanticsActions.OnClick)
                settle()
                assertWarpSelection("Travel WARP")
                assertEquals("warp-profile-${second.id}", preferencesStore.load().selectedServerId)

                scrollTo(onAllNodesWithText("Home WARP").filterToOne(isSelectable()))
                    .performSemanticsAction(SemanticsActions.OnClick)
                settle()
                assertWarpSelection("Home WARP")

                scrollTo(onNodeWithText("Home WARP"))
                clickDeleteButton(0)
                onNodeWithText("Удалить профиль?").assertIsDisplayed()
                onNodeWithText("Отмена").performClick()
                settle()
                assertWarpSelection("Home WARP")
                assertEquals(listOf(first.id, second.id), profileStore.load().map(DesktopWarpProfileSlot::id))

                scrollTo(onNodeWithText("Home WARP"))
                clickDeleteButton(0)
                confirmDelete()
                settle()
                assertWarpSelection("Travel WARP")
                assertEquals(listOf(second.id), profileStore.load().map(DesktopWarpProfileSlot::id))
                assertEquals("warp-profile-${second.id}", preferencesStore.load().selectedServerId)

                scrollTo(onNodeWithText("Travel WARP"))
                clickDeleteButton(0)
                confirmDelete()
                settle()
                scrollTo(onNodeWithText("Конфиг ещё не добавлен")).assertIsDisplayed()
                assertEquals(emptyList<DesktopWarpProfileSlot>(), profileStore.load())
                assertEquals(null, preferencesStore.load().selectedServerId)
            }
        }

        DesktopAppTestFixture(home).use { fixture ->
            runComposeUiTest {
                mainClock.autoAdvance = false
                setContent { fixture.Content() }
                settle()
                openWarpSettings()
                scrollTo(onNodeWithText("Конфиг ещё не добавлен")).assertIsDisplayed()
                assertEquals(emptyList<DesktopWarpProfileSlot>(), profileStore.load())
                assertEquals(null, preferencesStore.load().selectedServerId)
            }
        }
    }

    private fun ComposeUiTest.assertWarpSelection(name: String) {
        onAllNodesWithText(name).filterToOne(isSelectable()).assertIsSelected()
        listOf("Home WARP", "Travel WARP").filterNot { it == name }.forEach { otherName ->
            if (onAllNodesWithText(otherName).fetchSemanticsNodes().isNotEmpty()) {
                onAllNodesWithText(otherName).filterToOne(isSelectable()).assertIsNotSelected()
            }
        }
    }

    private fun ComposeUiTest.clickDeleteButton(index: Int) {
        onAllNodesWithText("Удалить")[index].performClick()
    }

    private fun ComposeUiTest.confirmDelete() {
        val deleteButtons = onAllNodesWithText("Удалить")
        deleteButtons[deleteButtons.fetchSemanticsNodes().size - 1].performClick()
    }

    private fun ComposeUiTest.openWarpSettings() {
        onAllNodesWithText("Настройки").filterToOne(hasClickAction() and !isSelectable())
            .performSemanticsAction(SemanticsActions.OnClick)
        settle()
        onAllNodesWithText("WARP").filterToOne(isSelectable())
            .performSemanticsAction(SemanticsActions.OnClick)
        settle()
    }

    private fun ComposeUiTest.settle() {
        mainClock.advanceTimeBy(600)
        waitForIdle()
    }

    private fun profileSlot(name: String, endpoint: String): DesktopWarpProfileSlot {
        val profile = when (
            val parsed = DesktopWarpProfile.parse(
                """
                [Interface]
                PrivateKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
                Address = 10.64.0.2/32
                DNS = 1.1.1.1
                MTU = 1280
                Jc = 5
                Jmin = 100
                Jmax = 200

                [Peer]
                PublicKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
                AllowedIPs = 0.0.0.0/0
                Endpoint = $endpoint
                PersistentKeepalive = 25
                """.trimIndent(),
            )
        ) {
            is DesktopWarpProfileResult.Parsed -> parsed.profile
            else -> error("Test profile must parse")
        }
        return DesktopWarpProfileSlot(UUID.randomUUID().toString(), name, profile)
    }
}
