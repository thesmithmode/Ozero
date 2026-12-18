package ru.ozero.desktop

import ru.ozero.desktop.settings.DesktopStrings
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.foundation.ScrollState
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.filterToOne
import androidx.compose.ui.test.hasAnySibling
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runComposeUiTest
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.swing.SwingUtilities
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import ru.ozero.desktop.engines.warp.DesktopWarpPlatform
import ru.ozero.desktop.engines.warp.DesktopWarpRuntimeState
import ru.ozero.desktop.settings.DESKTOP_WARP_RUNTIME_TITLE
import ru.ozero.desktop.settings.DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX
import ru.ozero.desktop.settings.DESKTOP_TGWSS_BLOCKER_UI
import ru.ozero.desktop.settings.DesktopAppMode
import ru.ozero.desktop.settings.DesktopEngineOption
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopSubscriptionGroup
import ru.ozero.desktop.settings.DesktopSubscriptionStore
import ru.ozero.desktop.settings.DesktopUserPreferences

/**
 * Renders the real desktop application root against a temporary user home and walks every
 * settings destination without starting a VPN session.
 */
@OptIn(ExperimentalTestApi::class)
internal class OzeroDesktopAppNavigationTest : OzeroDesktopAppNavigationTestFixture() {
    @Test
    fun `slow WARP probe leaves settings responsive and runs once across navigation`() {
        val preferences = DesktopUserPreferences(
            appMode = DesktopAppMode.EXPERT,
            manualEngineId = "SINGBOX",
            engineAutoPriority = listOf("WARP", "SINGBOX"),
        )
        DesktopPreferencesStore().save(preferences)
        val calls = AtomicInteger()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        DesktopAppTestFixture(home).use { fixture ->
            runComposeUiTest {
                mainClock.autoAdvance = false
                try {
                    setContent {
                        val support = rememberDesktopWarpRuntimeSupport(DesktopWarpPlatform.WINDOWS_X64) {
                            check(!SwingUtilities.isEventDispatchThread())
                            calls.incrementAndGet()
                            started.countDown()
                            check(release.await(30, TimeUnit.SECONDS))
                            windowsWarpSupport(serviceAvailable = true)
                        }
                        fixture.Content(warpRuntimeSupport = support)
                    }
                    settle()
                    assertTrue(started.await(5, TimeUnit.SECONDS))
                    clickDock("Настройки")
                    clickText("WARP")
                    onNodeWithText("Проверяем доступность службы WARP…").assertIsDisplayed()
                    assertEquals("SINGBOX", DesktopPreferencesStore().load().manualEngineId)
                    assertEquals(preferences.engineAutoPriority, DesktopPreferencesStore().load().engineAutoPriority)
                    release.countDown()
                    waitUntil(timeoutMillis = 10_000) {
                        mainClock.advanceTimeByFrame()
                        onAllNodesWithText(DESKTOP_WARP_RUNTIME_TITLE).fetchSemanticsNodes().isNotEmpty()
                    }
                    back()
                    back()
                    clickDock("Настройки")
                    clickText("WARP")
                    onNodeWithText(DESKTOP_WARP_RUNTIME_TITLE).assertIsDisplayed()
                    assertEquals(1, calls.get())
                    assertEquals("SINGBOX", DesktopPreferencesStore().load().manualEngineId)
                    assertEquals(preferences.engineAutoPriority, DesktopPreferencesStore().load().engineAutoPriority)
                } finally {
                    release.countDown()
                }
            }
        }
    }

    @Test
    fun `only launch plans that use WARP wait for the broker`() {
        val pending = windowsWarpSupport(serviceAvailable = true).copy(state = DesktopWarpRuntimeState.CHECKING)
        val automatic = DesktopUserPreferences(autoConnect = true, engineAutoPriority = listOf("WARP", "SINGBOX"))
        assertTrue(automatic.awaitingWarpSupport(pending))
        assertTrue(automatic.copy(manualEngineId = "WARP").awaitingWarpSupport(pending))
        assertTrue(!automatic.copy(manualEngineId = "SINGBOX").awaitingWarpSupport(pending))
        assertTrue(!automatic.copy(engineAutoPriority = listOf("SINGBOX")).awaitingWarpSupport(pending))
        assertTrue(!automatic.awaitingWarpSupport(windowsWarpSupport(serviceAvailable = true)))
        assertTrue(!automatic.awaitingWarpSupport(windowsWarpSupport(serviceAvailable = false)))
    }

    @Test
    fun `available WARP service allows selecting the engine from home`() {
        DesktopPreferencesStore().save(
            DesktopUserPreferences(appMode = DesktopAppMode.EXPERT, manualEngineId = "SINGBOX"),
        )
        withApp(warpRuntimeSupport = windowsWarpSupport(serviceAvailable = true)) {
            onNodeWithTag("${DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX}WARP").assertIsEnabled().performClick()
            settle()
            onNodeWithContentDescription("Подключить VPN").assertIsDisplayed()
            assertEquals("WARP", DesktopPreferencesStore().load().manualEngineId)
        }
    }

    @Test
    @Timeout(value = 900, unit = TimeUnit.SECONDS)
    fun `app root renders home and every settings destination`() {
        DesktopSubscriptionStore().save(
            listOf(
                DesktopSubscriptionGroup(
                    id = DesktopSubscriptionStore.newGroupId(),
                    name = "Test subscription",
                    url = "https://subscription.example/subscription",
                    autoUpdate = false,
                ),
            ),
        )
        DesktopAppTestFixture(home).use { fixture ->
            runComposeUiTest {
                mainClock.autoAdvance = false
                val settingsScroll = ScrollState(0)
                setContent { fixture.Content(settingsScrollState = settingsScroll) }
                settle()
                onNode(hasText("Главная") and hasClickAction()).assertExists()

                val destinations = listOf(
                    "Auto-режим", "ByeDPI args", "DNS для TUN", "FPTN", "gfVPN",
                    "MasterDNS", "Opera Proxy", "Telegram WSS", "URnetwork", "WARP", "Sing-box", "Логи",
                    "Статистика трафика", "Экспорт / Импорт", "Язык", "О приложении",
                )
                // Auto-mode row is shown only in expert mode, as on Android.
                clickDock("Настройки")
                assertTrue(onAllNodesWithText("Внешний вид").fetchSemanticsNodes().isEmpty())
                assertTrue(onAllNodesWithText("Тема оформления").fetchSemanticsNodes().isEmpty())
                assertTrue(onAllNodesWithText("Язык").fetchSemanticsNodes().isNotEmpty())
                onAllNodesWithText("Экспертный").filterToOne(hasClickAction())
                    .performSemanticsAction(SemanticsActions.OnClick)
                settle()
                back()
                for (destination in destinations) {
                    println("navigation: $destination at ${System.currentTimeMillis()}")
                    clickDock("Настройки")
                    clickText(if (destination == "Статистика трафика") "История сессий" else destination)
                    onAllNodesWithText(destination).fetchSemanticsNodes().let {
                        assertTrue(it.isNotEmpty(), "$destination page must render its title")
                    }
                    if (destination == "gfVPN") {
                        onNodeWithText("Добавьте ссылку на сервер или подписку.").assertIsDisplayed()
                        onNodeWithText("Подключить gfVPN").assertIsNotEnabled()
                    }
                    if (destination == "DNS для TUN") {
                        onNodeWithText(
                            "Выбранный DNS используется для трафика через VPN в policy-TUN. Для правил DIRECT " +
                                "используется отдельный DNS Яндекса.",
                        )
                            .assertIsDisplayed()
                        onNodeWithText("DNS-сервер").assertIsDisplayed()
                    }
                    back()
                    if (onAllNodesWithText("Главная").fetchSemanticsNodes().isEmpty()) back()
                }

                clickDock("Параметры")
                assertTrue(onAllNodesWithText("Auto-режим").fetchSemanticsNodes().isNotEmpty())
                back()
                clickDock("Настройки")
                onAllNodesWithText("WARP").filterToOne(isSelectable())
                    .performSemanticsAction(SemanticsActions.OnClick)
                settle()
                back()
                assertEngineChipNavigationBehavior()
                clickDock("Параметры")
                assertTrue(onAllNodesWithText("WARP").fetchSemanticsNodes().isNotEmpty())
                back()
                onNode(hasText("Главная") and hasClickAction()).assertExists()

                clickDock("Настройки")
                val settings = onNodeWithTag("desktop-settings-list")
                runOnIdle { settingsScroll.dispatchRawDelta(600f) }
                settle()
                val scrollBefore = settings.fetchSemanticsNode()
                    .config[SemanticsProperties.VerticalScrollAxisRange].value()
                assertTrue(scrollBefore > 0f)
                clickText("О приложении")
                back()
                val scrollAfter = settings.fetchSemanticsNode()
                    .config[SemanticsProperties.VerticalScrollAxisRange].value()
                assertEquals(scrollBefore, scrollAfter)
                back()

                clickDock("Туннелирование")
                back()
            }
        }
        assertTrue(Files.isDirectory(home))
    }

    @Test
    @Timeout(value = 180, unit = TimeUnit.SECONDS)
    fun `manual singbox connect without a profile is blocked with an actionable message`() {
        DesktopPreferencesStore().save(
            DesktopUserPreferences(
                appMode = DesktopAppMode.EXPERT,
                manualEngineId = "SINGBOX",
            ),
        )
        withApp {
            onNodeWithContentDescription("Подключить VPN").assertIsEnabled().performClick()
            settle()
            val setupMessage = "Импортируйте или выберите профиль Sing-box в его настройках."
            onNodeWithText("Подробнее").assertIsDisplayed().performClick()
            onNodeWithTag(HOME_ERROR_DETAILS_MESSAGE_TEST_TAG).assertTextEquals(setupMessage)
            onNodeWithText("Закрыть").performClick()
            settle()
            onNodeWithTag(HOME_ERROR_DETAILS_TEST_TAG).assertDoesNotExist()
            onNodeWithText("Открыть настройки движка").assertIsEnabled()
                .performSemanticsAction(SemanticsActions.OnClick)
            settle()
            onNodeWithText("Sing-box").assertIsDisplayed()
        }
    }

    @Test
    @Timeout(value = 180, unit = TimeUnit.SECONDS)
    fun `manual FPTN connect without a token is blocked with its setup guidance`() {
        DesktopPreferencesStore().save(
            DesktopUserPreferences(
                appMode = DesktopAppMode.EXPERT,
                manualEngineId = "FPTN",
            ),
        )

        withApp {
            onNodeWithContentDescription("Подключить VPN").assertIsEnabled().performClick()
            settle()
            onNodeWithText("Подробнее").assertIsDisplayed().performClick()
            onNodeWithTag(HOME_ERROR_DETAILS_MESSAGE_TEST_TAG).assertTextEquals(
                "Импортируйте токен FPTN и выберите сервер в настройках движка.",
            )
            onNodeWithText("Закрыть").performClick()
            settle()
            onNodeWithTag(HOME_ERROR_DETAILS_TEST_TAG).assertDoesNotExist()
            onNodeWithText("Открыть настройки движка").assertIsEnabled()
                .performSemanticsAction(SemanticsActions.OnClick)
            settle()
            onNodeWithText("Импортировать токен").assertIsDisplayed()
        }
    }

    @Test
    @Timeout(value = 300, unit = TimeUnit.SECONDS)
    fun `app mode change persists when the root is reopened`() {
        withApp {
            clickDock("Настройки")
            onAllNodesWithText("Экспертный").filterToOne(hasClickAction())
                .performSemanticsAction(SemanticsActions.OnClick)
            settle()
            back()
            clickDock("Настройки")
            assertTrue(onAllNodesWithText("Auto-режим").fetchSemanticsNodes().isNotEmpty())
        }

        assertEquals(DesktopAppMode.EXPERT, DesktopPreferencesStore().load().appMode)

        withApp {
            clickDock("Настройки")
            assertTrue(onAllNodesWithText("Auto-режим").fetchSemanticsNodes().isNotEmpty())
            assertTrue(onAllNodesWithText("Экспертный").fetchSemanticsNodes().isNotEmpty())
        }
    }

    @Test
    @Timeout(value = 300, unit = TimeUnit.SECONDS)
    fun `language selection persists and is restored by the app root`() {
        withApp {
            clickDock("Настройки")
            clickText("Язык")
            onAllNodesWithText("English").filterToOne(isSelectable())
                .performSemanticsAction(SemanticsActions.OnClick)
            settle()
            onAllNodesWithText("English").filterToOne(isSelectable())
                .fetchSemanticsNode().config[SemanticsProperties.Selected].let { assertTrue(it) }
        }

        assertEquals("en", DesktopPreferencesStore().load().languageTag)

        withApp {
            // The dock and the settings page now use the English Android resources.
            assertTrue(onAllNodesWithText("Главная").fetchSemanticsNodes().isEmpty())
            clickDock(ru.ozero.desktop.settings.DesktopStrings.get("tab_settings", "en"))
            assertTrue(onAllNodesWithText("Connection").fetchSemanticsNodes().isNotEmpty())
            assertTrue(onAllNodesWithText("Подключение").fetchSemanticsNodes().isEmpty())
        }
    }

    @Test
    fun `WARP and MASQUE share one settings entry whose transport toggle moves a manual WARP choice`() {
        DesktopPreferencesStore().save(DesktopUserPreferences(manualEngineId = DesktopEngineOption.WARP.name))
        withApp {
            clickDock("Настройки")
            assertTrue(onAllNodesWithText("WARP 2 (MASQUE)").fetchSemanticsNodes().isEmpty())
            assertTrue(onAllNodesWithTag("desktop-settings-engine-masque").fetchSemanticsNodes().isEmpty())
            onNodeWithTag("desktop-settings-engine-warp").assertIsSelected()
            clickText("WARP")
            onNodeWithTag("warp_transport_wireguard").assertIsSelected()
            onNodeWithTag("warp_transport_masque").performClick()
            settle()
            onNodeWithTag("warp_transport_masque").assertIsSelected()
            assertTrue(onAllNodesWithText("WARP 2 (MASQUE)").fetchSemanticsNodes().isNotEmpty())
            assertEquals(DesktopEngineOption.MASQUE.name, DesktopPreferencesStore().load().manualEngineId)
            back()
            // The single WARP row stays selected and clicking it keeps the MASQUE transport.
            onNodeWithTag("desktop-settings-engine-warp").assertIsSelected().performClick()
            settle()
            assertEquals(DesktopEngineOption.MASQUE.name, DesktopPreferencesStore().load().manualEngineId)
            clickText("WARP")
            // The WARP entry opens on the transport the manual choice uses.
            onNodeWithTag("warp_transport_masque").assertIsSelected()
            onNodeWithTag("warp_transport_wireguard").performClick()
            settle()
            assertEquals(DesktopEngineOption.WARP.name, DesktopPreferencesStore().load().manualEngineId)
        }
        DesktopPreferencesStore().save(DesktopUserPreferences(manualEngineId = null))
        withApp {
            clickDock("Настройки")
            clickText("WARP")
            onNodeWithTag("warp_transport_masque").performClick()
            settle()
            onNodeWithTag("warp_transport_masque").assertIsSelected()
            // Auto mode is not switched to a manual engine by browsing transports.
            assertEquals(null, DesktopPreferencesStore().load().manualEngineId)
        }
    }

    @Test
    @Timeout(value = 300, unit = TimeUnit.SECONDS)
    fun `home engine chip switches from Auto to Sing-box and persists the selection`() {
        DesktopPreferencesStore().save(
            DesktopUserPreferences(
                appMode = DesktopAppMode.EXPERT,
                manualEngineId = null,
                engineAutoPriority = listOf(DesktopEngineOption.SINGBOX.name, DesktopEngineOption.WARP.name),
            ),
        )

        withApp {
            val singboxChip = onNodeWithTag("${DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX}${DesktopEngineOption.SINGBOX.name}")
            singboxChip.assertIsDisplayed().performClick()
            settle()

            onNodeWithText("Импортировать JSON-профиль").assertIsDisplayed()
            assertEquals(DesktopEngineOption.SINGBOX.name, DesktopPreferencesStore().load().manualEngineId)
        }

        assertEquals(DesktopEngineOption.SINGBOX.name, DesktopPreferencesStore().load().manualEngineId)
    }

    @Test
    @Timeout(value = 180, unit = TimeUnit.SECONDS)
    fun `auto mode priority controls persist both move directions while manual engine is selected`() {
        val initialPriority = listOf(
            DesktopEngineOption.SINGBOX.name,
            DesktopEngineOption.WARP.name,
            DesktopEngineOption.FPTN.name,
        )
        DesktopPreferencesStore().save(
            DesktopUserPreferences(
                appMode = DesktopAppMode.EXPERT,
                manualEngineId = DesktopEngineOption.SINGBOX.name,
                engineAutoPriority = initialPriority,
            ),
        )

        withApp {
            clickDock("Настройки")
            clickText("Auto-режим")
            onNodeWithText(
                "Сейчас выбран движок вручную. Auto-режим неактивен — изменения сохранятся, " +
                    "но применятся при возврате в Авто.",
            ).assertIsDisplayed()

            // The first row cannot move up; move the second row both ways to cover the
            // boundary and persistence dispatch without another root composition.
            onAllNodesWithContentDescription("Выше")[0].assertIsNotEnabled()
            onAllNodesWithContentDescription("Выше")[1].performClick()
            settle()
            assertEquals(
                listOf(DesktopEngineOption.WARP.name, DesktopEngineOption.SINGBOX.name, DesktopEngineOption.FPTN.name),
                DesktopPreferencesStore().load().engineAutoPriority,
            )
            onAllNodesWithContentDescription("Ниже")[0].performClick()
            settle()
            assertEquals(initialPriority, DesktopPreferencesStore().load().engineAutoPriority)
        }
    }

    @Test
    @Timeout(value = 300, unit = TimeUnit.SECONDS)
    fun `root share link import validates selects and persists only the Sing-box profile identity`() {
        val singboxScroll = ScrollState(0)
        withApp(singboxSettingsScrollState = singboxScroll) {
            clickDock("Настройки")
            clickText("Sing-box")
            val shareLinks = onNode(hasSetTextAction() and hasText("Ссылки серверов"))
            shareLinks.performTextReplacement("not a supported link")
            clickText("Разобрать ссылки")
            val invalidLinkError = onNodeWithText("Не найдены поддерживаемые серверы.")
            scrollTo(singboxScroll, invalidLinkError)
            invalidLinkError.assertIsDisplayed()

            scrollToStart(singboxScroll)
            shareLinks.performTextReplacement("trojan://p@trojan.example:443#Trojan")
            clickText("Разобрать ссылки")
            val importedProfile = onNodeWithText("Trojan")
            scrollTo(singboxScroll, importedProfile)
            importedProfile.assertIsDisplayed()
            clickText("Выбрать")
            scrollTo(singboxScroll, onNodeWithText("Сохранить выбранный профиль"))
            onNodeWithText("Импортированный профиль").assertIsDisplayed()
            clickText("Сохранить выбранный профиль")
            settle()
        }

        val savedPreferences = DesktopPreferencesStore().load()
        assertEquals("singbox", savedPreferences.lastEngineId)
        assertTrue(savedPreferences.selectedServerId.orEmpty().startsWith("sb-"))
        assertTrue(savedPreferences.selectedServerId.orEmpty().length > "sb-".length)
        assertTrue("trojan.example" !in savedPreferences.selectedServerId.orEmpty())

        withApp {
            clickDock("Настройки")
            clickText("Sing-box")
            onNodeWithText("Ранее выбран профиль sing-box", substring = true).assertIsDisplayed()
        }
    }

    @Test
    @Timeout(value = 600, unit = TimeUnit.SECONDS)
    fun `expert server dock resolves each manual engine destination and back returns home`() {
        val dockDestinations = listOf(
            null to "Auto-режим",
            DesktopEngineOption.BYEDPI.name to "ByeDPI args",
            DesktopEngineOption.URNETWORK.name to "URnetwork",
            DesktopEngineOption.WARP.name to "WARP",
            DesktopEngineOption.MASTERDNS.name to "MasterDNS",
            DesktopEngineOption.SINGBOX.name to "Sing-box",
            DesktopEngineOption.FPTN.name to "FPTN",
            DesktopEngineOption.OPERA.name to "Opera Proxy",
            // MASQUE opens the shared WARP screen on its transport.
            DesktopEngineOption.MASQUE.name to "WARP",
        )

        // The Servers dock item is a context-sensitive route: it opens the selected engine's
        // settings, and Back must restore the originating Home tab for every selection.
        for ((manualEngineId, destinationTitle) in dockDestinations) {
            DesktopPreferencesStore().save(
                DesktopUserPreferences(
                    appMode = DesktopAppMode.EXPERT,
                    manualEngineId = manualEngineId,
                ),
            )
            withApp {
                clickDock("Параметры")
                onNode(hasText(destinationTitle) and hasAnySibling(hasContentDescription("Назад")))
                    .assertIsDisplayed()
                back()
                onNode(hasText("Главная") and hasClickAction()).assertExists()
                assertTrue(onAllNodesWithText("Назад").fetchSemanticsNodes().isEmpty())
            }
        }
    }

    @Test
    @Timeout(value = 180, unit = TimeUnit.SECONDS)
    fun `unavailable engines reject manual selection but retain their home information routes`() {
        val unavailable = listOf(
            Triple(DesktopEngineOption.TGWSS.name, "Telegram WSS", DESKTOP_TGWSS_BLOCKER_UI),
        )
        DesktopPreferencesStore().save(DesktopUserPreferences(appMode = DesktopAppMode.EXPERT))
        DesktopAppTestFixture(home).use { fixture ->
            runComposeUiTest {
                mainClock.autoAdvance = false
                setContent { fixture.Content() }
                settle()
                for ((engineId, title, notice) in unavailable) {
                    assertThrows(IllegalArgumentException::class.java) {
                        DesktopUserPreferences(appMode = DesktopAppMode.EXPERT, manualEngineId = engineId)
                    }
                    runOnIdle { fixture.navigationState.selectDockTab(DesktopTab.Servers, engineId) }
                    settle()
                    val titles = onAllNodes(hasText(title) and hasAnySibling(hasContentDescription("Назад")))
                    titles.assertCountEquals(2)
                    titles[0].assertIsDisplayed()
                    titles[1].assertIsDisplayed()
                    onNodeWithText(notice).assertIsDisplayed()
                    back()
                    onNode(hasText("Главная") and hasClickAction()).assertExists()
                    assertTrue(onAllNodesWithText("Назад").fetchSemanticsNodes().isEmpty())
                    onNodeWithContentDescription("Назад").assertDoesNotExist()
                    assertEquals(DesktopTab.Home, fixture.navigationState.selectedTabState.value)
                    assertEquals(null, DesktopPreferencesStore().load().manualEngineId)
                }
            }
        }
    }
}
