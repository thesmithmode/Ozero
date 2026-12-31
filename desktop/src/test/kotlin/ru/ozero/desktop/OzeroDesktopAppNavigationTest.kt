package ru.ozero.desktop

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.InternalComposeApi
import androidx.compose.runtime.currentComposer
import androidx.compose.runtime.tooling.CompositionData
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.filterToOne
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnySibling
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runComposeUiTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import ru.ozero.desktop.engines.warp.DesktopWarpPlatform
import ru.ozero.desktop.engines.warp.DesktopWarpRuntimeState
import ru.ozero.desktop.settings.DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX
import ru.ozero.desktop.settings.DESKTOP_SINGBOX_SETTINGS_SCROLL_TEST_TAG
import ru.ozero.desktop.settings.DESKTOP_SPLIT_TUNNEL_SCROLL_TAG
import ru.ozero.desktop.settings.DESKTOP_SUBSCRIPTION_PROFILE_TEST_TAG_PREFIX
import ru.ozero.desktop.settings.DesktopEngineOption
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopStrings
import ru.ozero.desktop.settings.DesktopSubscriptionGroup
import ru.ozero.desktop.settings.DesktopSubscriptionStore
import ru.ozero.desktop.settings.DesktopUserPreferences
import ru.ozero.desktop.settings.DesktopWarpProfileStore
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.swing.SwingUtilities

/**
 * Renders the real desktop application root against a temporary user home and walks every
 * settings destination without starting a VPN session.
 */
@OptIn(ExperimentalTestApi::class, InternalComposeApi::class)
internal class OzeroDesktopAppNavigationTest : OzeroDesktopAppNavigationTestFixture() {
    @Test
    fun `header back returns settings links to settings then home`() {
        withApp {
            for (link in listOf("gfVPN", "Серверы / Double-hop", "Раздельное туннелирование")) {
                clickDock("Настройки")
                clickText(link)
                if (link == "Серверы / Double-hop") {
                    onNodeWithTag("servers_screen").assertIsDisplayed()
                    waitUntil(timeoutMillis = 5_000) {
                        mainClock.advanceTimeByFrame()
                        onAllNodesWithTag("servers_empty").fetchSemanticsNodes().isNotEmpty()
                    }
                    onNodeWithTag("servers_empty").assertIsDisplayed()
                }
                backControl().assertIsDisplayed()
                back()
                onNodeWithTag("desktop-settings-list").assertIsDisplayed()
                back()
                onNode(hasText("Главная") and hasClickAction()).assertIsDisplayed()
            }
        }
    }

    @Test
    fun `slow WARP probe leaves settings responsive and runs once across navigation`() {
        val preferences = DesktopUserPreferences(
            manualEngineId = "SINGBOX",
            engineAutoPriority = listOf("WARP", "SINGBOX"),
        )
        DesktopPreferencesStore().save(preferences)
        DesktopWarpProfileStore().save(listOf(localWarpSlot("Home WARP")))
        val calls = AtomicInteger()
        val observedSupport = java.util.concurrent.atomic.AtomicReference<DesktopWarpRuntimeState>()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        DesktopAppTestFixture(home).use { fixture ->
            runComposeUiTest {
                mainClock.autoAdvance = false
                try {
                    val settingsScroll = LazyListState()
                    settingsOverviewScrollState = settingsScroll
                    setContent {
                        val support = rememberDesktopWarpRuntimeSupport(DesktopWarpPlatform.WINDOWS_X64) {
                            check(!SwingUtilities.isEventDispatchThread())
                            calls.incrementAndGet()
                            started.countDown()
                            check(release.await(30, TimeUnit.SECONDS))
                            windowsWarpSupport(serviceAvailable = true)
                        }
                        observedSupport.set(support.state)
                        fixture.Content(settingsScrollState = settingsScroll, warpRuntimeSupport = support)
                    }
                    settle()
                    assertTrue(started.await(5, TimeUnit.SECONDS))
                    clickDock("Настройки")
                    clickText("WARP")
                    onNodeWithText("Home WARP").assertIsDisplayed()
                    assertEquals(DesktopWarpRuntimeState.CHECKING, observedSupport.get())
                    assertEquals("SINGBOX", DesktopPreferencesStore().load().manualEngineId)
                    assertEquals(preferences.engineAutoPriority, DesktopPreferencesStore().load().engineAutoPriority)
                    release.countDown()
                    waitUntil(timeoutMillis = 10_000) {
                        mainClock.advanceTimeByFrame()
                        observedSupport.get() != DesktopWarpRuntimeState.CHECKING
                    }
                    back()
                    back()
                    clickDock("Настройки")
                    clickText("WARP")
                    onNodeWithText("Home WARP").assertExists()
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
            DesktopUserPreferences(manualEngineId = "SINGBOX"),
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
                val settingsScroll = LazyListState()
                val splitTunnelScroll = ScrollState(0)
                settingsOverviewScrollState = settingsScroll
                lateinit var data: CompositionData
                setContent {
                    data = currentComposer.compositionData
                    fixture.Content(settingsScrollState = settingsScroll, splitTunnelScrollState = splitTunnelScroll)
                }
                settle()
                val appState = runOnIdle { data.rememberedAppState() }
                onNode(hasText("Главная") and hasClickAction()).assertExists()

                clickDock("Настройки")
                assertTrue(onAllNodesWithText("Внешний вид").fetchSemanticsNodes().isEmpty())
                assertTrue(onAllNodesWithText("Тема оформления").fetchSemanticsNodes().isEmpty())
                scrollToTarget(
                    settingsScroll, DesktopSettingsNavTestTags.SCROLL_CONTAINER,
                    onNodeWithTag(DesktopSettingsNavTestTags.LANGUAGE),
                )
                assertTrue(onAllNodesWithText("Язык").fetchSemanticsNodes().isNotEmpty())
                assertTrue(onAllNodesWithText("Режим интерфейса").fetchSemanticsNodes().isEmpty())
                back()
                verifySettingsDestinations(splitTunnelScroll, appState.gfVpnSettingsScrollState)

                clickDock("Параметры")
                assertTrue(onAllNodesWithText("Auto-режим").fetchSemanticsNodes().isNotEmpty())
                back()
                clickDock("Настройки")
                val warpChoice = onAllNodesWithText("WARP").filterToOne(isSelectable())
                scrollToTarget(settingsScroll, DesktopSettingsNavTestTags.SCROLL_CONTAINER, warpChoice)
                warpChoice.performSemanticsAction(SemanticsActions.OnClick)
                settle()
                back()
                assertEngineChipNavigationBehavior()
                clickDock("Параметры")
                assertTrue(onAllNodesWithText("WARP").fetchSemanticsNodes().isNotEmpty())
                back()
                onNode(hasText("Главная") and hasClickAction()).assertExists()

                verifyAboutPreservesSettingsScroll(settingsScroll)

                clickDock("Туннелирование")
                back()
            }
        }
        assertTrue(Files.isDirectory(home))
    }

    private fun ComposeUiTest.verifyAboutPreservesSettingsScroll(settingsScroll: LazyListState) {
        clickDock("Настройки")
        val settings = onNodeWithTag("desktop-settings-list")
        val about = onAllNodesWithText("О приложении").filterToOne(hasClickAction() and !isSelectable())
        scrollToTarget(settingsScroll, DesktopSettingsNavTestTags.SCROLL_CONTAINER, about)
        settle()
        val scrollBefore = settings.fetchSemanticsNode()
            .config[SemanticsProperties.VerticalScrollAxisRange].value()
        assertTrue(scrollBefore > 0f)
        clickText("О приложении")
        onNodeWithTag("about").assertIsDisplayed()
        onNodeWithTag("about_telegram").assertIsDisplayed()
        val aboutPage = hasAnyAncestor(hasTestTag("about"))
        val channel = hasAnyAncestor(hasTestTag("about_telegram"))
        onNode(aboutPage and hasClickAction() and !channel).assertIsEnabled().performClick()
        settle()
        onNodeWithTag("about").assertDoesNotExist()
        val scrollAfter = settings.fetchSemanticsNode()
            .config[SemanticsProperties.VerticalScrollAxisRange].value()
        assertEquals(scrollBefore, scrollAfter)
        back()
    }

    private fun ComposeUiTest.verifySettingsDestinations(splitTunnelScroll: ScrollState, gfVpnScroll: LazyListState) {
        val destinations = listOf(
            "Auto-режим", "ByeDPI args", "DNS для TUN", "FPTN", "gfVPN",
            "Opera Proxy", "URnetwork", "WARP", "Sing-box", "Логи",
            "Статистика трафика", "Экспорт / Импорт", "Язык", "О приложении",
        )
        for (destination in destinations) {
            println("navigation: $destination at ${System.currentTimeMillis()}")
            clickDock("Настройки")
            if (destination == "DNS для TUN") {
                clickText("Раздельное туннелирование")
                val dns = onAllNodesWithText(destination).filterToOne(hasClickAction() and !isSelectable())
                scrollToTarget(splitTunnelScroll, DESKTOP_SPLIT_TUNNEL_SCROLL_TAG, dns)
                dns.performSemanticsAction(SemanticsActions.OnClick)
                settle()
            } else {
                clickText(if (destination == "Статистика трафика") "История сессий" else destination)
            }
            val title = if (destination == "ByeDPI args") "ByeDPI" else destination
            assertTrue(onAllNodesWithText(title).fetchSemanticsNodes().isNotEmpty(), "Missing title: $title")
            if (destination == "gfVPN") {
                onAllNodesWithText(title).assertCountEquals(1)
                val empty = onNodeWithText("Добавьте ссылку на сервер или подписку.")
                scrollTo(gfVpnScroll, empty)
                empty.assertIsDisplayed()
                onNodeWithContentDescription("Дополнительные настройки gfVPN").performClick()
                settle()
                scrollToStart(gfVpnScroll)
                onNodeWithText("Встроенное стороннее ядро работает с правами приложения.").assertExists()
                val catalog = onNodeWithTag("gfvpn-load-cyberportal-catalog")
                scrollTo(gfVpnScroll, catalog)
                catalog.assertIsDisplayed().assertIsEnabled().performClick()
                settle()
                onNodeWithText("При загрузке каталога Cyberportal увидит ваш IP", substring = true)
                    .assertIsDisplayed()
                onNodeWithTag("gfvpn-cyberportal-consent-cancel").performClick()
                settle()
                back()
            }
            if (destination == "DNS для TUN") {
                onNodeWithText(
                    "Выбранный DNS используется для трафика через VPN в policy-TUN. Для правил DIRECT " +
                        "используется отдельный DNS Яндекса.",
                ).assertIsDisplayed()
                onNodeWithText("DNS-сервер").assertIsDisplayed()
            }
            back()
            if (destination == "DNS для TUN") back()
            if (onAllNodesWithText("Главная").fetchSemanticsNodes().isEmpty()) back()
        }
    }

    @Test
    @Timeout(value = 180, unit = TimeUnit.SECONDS)
    fun `manual singbox connect without a profile is blocked with an actionable message`() {
        DesktopPreferencesStore().save(
            DesktopUserPreferences(
                manualEngineId = "SINGBOX",
            ),
        )
        withApp {
            onNodeWithContentDescription("Подключить VPN").assertIsEnabled().performClick()
            settle()
            onNodeWithText("Подробнее").assertDoesNotExist()
            clickDock("Параметры")
            settle()
            onNodeWithText("Sing-box").assertIsDisplayed()
        }
    }

    @Test
    @Timeout(value = 180, unit = TimeUnit.SECONDS)
    fun `manual FPTN connect without a token is blocked with its setup guidance`() {
        DesktopPreferencesStore().save(
            DesktopUserPreferences(
                manualEngineId = "FPTN",
            ),
        )

        withApp {
            onNodeWithContentDescription("Подключить VPN").assertIsEnabled().performClick()
            settle()
            onNodeWithText("Подробнее").assertDoesNotExist()
            clickDock("Параметры")
            settle()
            onNodeWithTag("fptn_token_save").assertIsDisplayed()
        }
    }

    @Test
    @Timeout(value = 300, unit = TimeUnit.SECONDS)
    fun `settings retain full navigation when reopened`() {
        repeat(2) {
            withApp {
                clickDock("Настройки")
                assertTrue(onAllNodesWithText("Auto-режим").fetchSemanticsNodes().isNotEmpty())
                assertTrue(onAllNodesWithText("Режим интерфейса").fetchSemanticsNodes().isEmpty())
            }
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
    fun `WARP transports share one menu and changing the saved engine takes an explicit action`() {
        DesktopPreferencesStore().save(DesktopUserPreferences(manualEngineId = DesktopEngineOption.WARP.name))
        withApp {
            clickDock("Настройки")
            scrollToTarget(
                checkNotNull(settingsOverviewScrollState), DesktopSettingsNavTestTags.SCROLL_CONTAINER,
                onNodeWithTag("desktop-settings-engine-warp"),
            ).assertIsSelected()
            onNodeWithTag("desktop-settings-engine-masque").assertDoesNotExist()
            clickText("WARP")
            onNodeWithTag("warp_info_button").assertExists()
            onNodeWithTag("warp_transport_awg").assertIsSelected()
            onNodeWithTag("warp_transport_masque").performClick()
            settle()
            onNodeWithText("Зарегистрировать WARP").assertExists()
            assertEquals(DesktopEngineOption.WARP.name, DesktopPreferencesStore().load().manualEngineId)
            onNodeWithTag("warp_transport_apply").performClick()
            settle()
            assertEquals(DesktopEngineOption.WARP.name, DesktopPreferencesStore().load().manualEngineId)
            assertEquals(DesktopEngineOption.MASQUE.name, DesktopPreferencesStore().load().warpTransportId)
            back()
            scrollToTarget(
                checkNotNull(settingsOverviewScrollState), DesktopSettingsNavTestTags.SCROLL_CONTAINER,
                onNodeWithTag("desktop-settings-engine-warp"),
            ).assertIsSelected()
            clickText("WARP")
            onNodeWithTag("warp_transport_masque").assertIsSelected()
            onNodeWithTag("warp_transport_awg").performClick()
            settle()
            onNodeWithTag("warp_info_button").assertExists()
            back()
            assertEquals(DesktopEngineOption.WARP.name, DesktopPreferencesStore().load().manualEngineId)
            assertEquals(DesktopEngineOption.MASQUE.name, DesktopPreferencesStore().load().warpTransportId)
        }
        DesktopPreferencesStore().save(DesktopUserPreferences(manualEngineId = null))
        withApp {
            clickDock("Настройки")
            clickText("WARP")
            onNodeWithTag("warp_transport_masque").performClick()
            settle()
            onNodeWithText("Зарегистрировать WARP").assertExists()
            assertEquals(null, DesktopPreferencesStore().load().manualEngineId)
        }
    }

    @Test
    @Timeout(value = 300, unit = TimeUnit.SECONDS)
    fun `home engine chip switches from Auto to Sing-box and persists the selection`() {
        DesktopPreferencesStore().save(
            DesktopUserPreferences(
                manualEngineId = null,
                engineAutoPriority = listOf(DesktopEngineOption.SINGBOX.name, DesktopEngineOption.WARP.name),
            ),
        )

        val homeScroll = ScrollState(0)
        withApp(homeScrollState = homeScroll) {
            val singboxChip = onNodeWithTag("${DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX}${DesktopEngineOption.SINGBOX.name}")
            singboxChip.assertIsDisplayed().performClick()
            settle()
            singboxChip.assertIsSelected().performClick()
            settle()
            onNodeWithText("Импортировать JSON-профиль").assertDoesNotExist()
            onNodeWithText("Открыть настройки движка").assertDoesNotExist()
            clickDock("Параметры")
            settle()

            onNodeWithTag("singbox_add_button").assertIsEnabled().performClick()
            settle()
            onNodeWithText("Загрузить из файла").assertIsDisplayed().assertIsEnabled()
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
    fun `root share link import saves a local group and persists the selected profile`() {
        val singboxScroll = LazyListState()
        withApp(singboxSettingsScrollState = singboxScroll) {
            clickDock("Настройки")
            clickText("Sing-box")
            openSingboxAdd("Добавить ссылки вручную")
            val shareLinks = onNodeWithTag("singbox_manual_input")
            fun assertImportError(input: String, error: String) {
                shareLinks.performTextReplacement(input)
                clickText("Сохранить")
                waitUntil(timeoutMillis = 10_000) {
                    mainClock.advanceTimeByFrame()
                    onAllNodesWithText(error).fetchSemanticsNodes().isNotEmpty()
                }
                onNodeWithText(error).assertIsDisplayed()
                assertTrue(DesktopSubscriptionStore().load().isEmpty())
            }
            assertImportError("not a supported link", "Не найдено валидных ссылок")
            assertImportError(
                "vless://00000000-0000-4000-8000-000000000000@node1.example:443?" +
                    "encryption=unsupported&security=tls&sni=node1.example#Node1",
                "Поддерживаемые профили не найдены",
            )

            shareLinks.performTextReplacement("trojan://p@trojan.example:443#Trojan")
            clickText("Сохранить")
            waitUntil(timeoutMillis = 10_000) {
                mainClock.advanceTimeByFrame()
                onAllNodesWithTag("singbox_manual_input").fetchSemanticsNodes().isEmpty()
            }
            settle()
            val group = DesktopSubscriptionStore().load().single()
            assertTrue(group.local)
            val profile = group.profiles.single()
            assertEquals("Trojan", profile.name)
            assertTrue("trojan.example" in profile.profileJson)
            scrollToTarget(
                singboxScroll, DESKTOP_SINGBOX_SETTINGS_SCROLL_TEST_TAG,
                onNodeWithTag("singbox-group-toggle-${group.id}"),
            ).performClick()
            settle()
            scrollToTarget(
                singboxScroll, DESKTOP_SINGBOX_SETTINGS_SCROLL_TEST_TAG,
                onNodeWithTag(DESKTOP_SUBSCRIPTION_PROFILE_TEST_TAG_PREFIX + group.id + ":" + profile.id),
            ).performClick()
            settle()
            assertEquals("sb-${profile.id}", DesktopPreferencesStore().load().singboxSelectionId)
        }

        val savedPreferences = DesktopPreferencesStore().load()
        assertTrue(savedPreferences.singboxSelectionId.orEmpty().startsWith("sb-"))
        assertTrue(savedPreferences.singboxSelectionId.orEmpty().length > "sb-".length)
        assertTrue("trojan.example" !in savedPreferences.singboxSelectionId.orEmpty())
        val savedGroup = DesktopSubscriptionStore().load().single()
        val savedProfile = savedGroup.profiles.single()
        assertEquals("sb-${savedProfile.id}", savedPreferences.singboxSelectionId)

        val reopenedScroll = LazyListState()
        withApp(singboxSettingsScrollState = reopenedScroll) {
            clickDock("Настройки")
            clickText("Sing-box")
            scrollToTarget(
                reopenedScroll, DESKTOP_SINGBOX_SETTINGS_SCROLL_TEST_TAG,
                onNodeWithTag("singbox-group-toggle-${savedGroup.id}"),
            ).performClick()
            settle()
            scrollToTarget(
                reopenedScroll, DESKTOP_SINGBOX_SETTINGS_SCROLL_TEST_TAG,
                onNodeWithTag(DESKTOP_SUBSCRIPTION_PROFILE_TEST_TAG_PREFIX + savedGroup.id + ":" + savedProfile.id),
            ).assertIsSelected()
        }
    }

    @Test
    @Timeout(value = 600, unit = TimeUnit.SECONDS)
    fun `expert server dock resolves each manual engine destination and back returns home`() {
        val dockDestinations = listOf(
            null to "Auto-режим",
            DesktopEngineOption.BYEDPI.name to "ByeDPI",
            DesktopEngineOption.URNETWORK.name to "URnetwork",
            DesktopEngineOption.WARP.name to "WARP",
            DesktopEngineOption.SINGBOX.name to "Sing-box",
            DesktopEngineOption.FPTN.name to "FPTN",
            DesktopEngineOption.OPERA.name to "Opera Proxy",
            DesktopEngineOption.MASQUE.name to "WARP",
        )

        // The Servers dock item is a context-sensitive route: it opens the selected engine's
        // settings, and Back must restore the originating Home tab for every selection.
        for ((manualEngineId, destinationTitle) in dockDestinations) {
            DesktopPreferencesStore().save(
                DesktopUserPreferences(
                    manualEngineId = manualEngineId,
                ),
            )
            withApp {
                clickDock("Параметры")
                if (destinationTitle == "WARP") {
                    onNode(hasText(destinationTitle) and hasAnySibling(hasContentDescription("Назад")))
                        .assertIsDisplayed()
                } else {
                    onNodeWithText(destinationTitle).assertIsDisplayed()
                }
                backControl().assertIsDisplayed().assertIsEnabled()
                back()
                onNode(hasText("Главная") and hasClickAction()).assertExists()
                assertTrue(onAllNodesWithText("Назад").fetchSemanticsNodes().isEmpty())
            }
        }
    }

    @Test
    @Timeout(value = 180, unit = TimeUnit.SECONDS)
    fun `legacy Telegram shortcuts cannot open a desktop engine page`() {
        assertThrows(IllegalArgumentException::class.java) {
            DesktopUserPreferences(manualEngineId = "TGWSS")
        }
        DesktopAppTestFixture(home).use { fixture ->
            runComposeUiTest {
                mainClock.autoAdvance = false
                setContent { fixture.Content() }
                settle()
                onNodeWithText("Telegram WSS").assertDoesNotExist()
                runOnIdle { fixture.navigationState.selectDockTab(DesktopTab.Servers, "TGWSS") }
                settle()
                onNodeWithText("Telegram WSS").assertDoesNotExist()
                assertEquals(SettingsDestination.AutoMode, fixture.navigationState.settingsDestinationState.value)
                back()
                assertEquals(DesktopTab.Home, fixture.navigationState.selectedTabState.value)
                assertEquals(null, DesktopPreferencesStore().load().manualEngineId)
            }
        }
    }
}
