package ru.ozero.desktop

import androidx.compose.foundation.ScrollState
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.filterToOne
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runComposeUiTest
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.engines.gfvpn.GfVpnDesktopRuntimeSupport
import ru.ozero.desktop.engines.warp.DesktopWarpSupport
import ru.ozero.desktop.settings.DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX
import ru.ozero.desktop.settings.DESKTOP_ENGINE_SCROLLBAR_TEST_TAG
import ru.ozero.desktop.settings.DESKTOP_TGWSS_BLOCKER_UI
import ru.ozero.desktop.settings.DesktopAppMode
import ru.ozero.desktop.settings.DesktopColorMode
import ru.ozero.desktop.settings.DesktopEngineOption
import ru.ozero.desktop.settings.DesktopLogStore
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopSubscriptionGroup
import ru.ozero.desktop.settings.DesktopSubscriptionStore
import ru.ozero.desktop.settings.DesktopUserPreferences
import ru.ozero.desktop.settings.DesktopRoutingPolicyStore
import ru.ozero.desktop.vpn.routing.DesktopRoutingPolicyJson
import ru.ozero.shared.routingui.RoutingPolicyEditorTags

/**
 * Renders the real desktop application root against a temporary user home and walks every
 * settings destination without starting a VPN session.
 */
@OptIn(ExperimentalTestApi::class)
class OzeroDesktopAppNavigationTest {
    @TempDir
    lateinit var home: Path

    private var originalHome: String? = null

    @BeforeEach
    fun isolateUserHome() {
        // Stores prefer these variables over user.home; only run when they cannot redirect
        // the app away from the temporary home.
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

    // The app root runs periodic status effects, so the test clock is advanced in bounded steps
    // instead of waiting for an idle state that never arrives.
    private fun ComposeUiTest.settle() {
        mainClock.advanceTimeBy(600)
        waitForIdle()
    }

    private fun ComposeUiTest.clickText(text: String) {
        onAllNodesWithText(text).filterToOne(hasClickAction() and !isSelectable())
            .performSemanticsAction(SemanticsActions.OnClick)
        settle()
    }

    private fun ComposeUiTest.clickDock(text: String) {
        onNode(hasText(text) and hasClickAction()).performClick()
        settle()
    }

    private fun ComposeUiTest.back() {
        onNode(hasContentDescription("Назад")).performClick()
        settle()
    }

    private fun withApp(content: ComposeUiTest.() -> Unit) {
        DesktopAppTestFixture(home).use { fixture ->
            runComposeUiTest {
                mainClock.autoAdvance = false
                setContent { fixture.Content() }
                settle()
                content()
            }
        }
    }

    private fun ComposeUiTest.assertEngineChipNavigationBehavior() {
        val warpChip = onNodeWithTag("${DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX}WARP")
        warpChip.assertIsEnabled()
        if (DesktopWarpSupport.current().canConnect) {
            // This is the actual supported selection path on this host.
            warpChip.performClick()
            settle()
        } else {
            // Capability-unavailable chips remain actionable as information links and
            // must not enable an unsupported connection attempt.
            warpChip.performClick()
            settle()
            onNodeWithText("Импорт профиля").assertIsDisplayed()
            onNodeWithText(
                "WARP-профили можно зарегистрировать, импортировать, копировать и просматривать. " +
                    "Для подключения не выполнены системные требования.",
            ).assertIsDisplayed()
            back()
            onNodeWithContentDescription("Подключить VPN").assertIsNotEnabled()
        }
        for ((engineId, explanation) in listOf(
            "TGWSS" to DESKTOP_TGWSS_BLOCKER_UI,
            "GFVPN" to GfVpnDesktopRuntimeSupport.USER_NOTICE,
        )) {
            onNodeWithTag(DESKTOP_ENGINE_SCROLLBAR_TEST_TAG).performMouseInput {
                moveTo(centerLeft.copy(x = 2f))
                press()
                moveTo(center)
                moveTo(centerRight)
                release()
            }
            val engineChip = onNodeWithTag("$DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX$engineId")
            engineChip.assertIsDisplayed().performClick()
            settle()
            onNodeWithText(explanation).assertIsDisplayed()
            back()
            onNodeWithTag("${DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX}WARP")
                .fetchSemanticsNode()
                .config[SemanticsProperties.Selected]
                .let { assertTrue(it, "$engineId must not replace the selected WARP engine") }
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
                    "Auto-режим", "ByeDPI args", "DNS для TUN", "FPTN", "gfVPN", "WARP 2 (MASQUE)",
                    "MasterDNS", "Opera Proxy", "Telegram WSS", "URnetwork", "WARP", "Sing-box", "Логи",
                    "Статистика трафика", "Экспорт / Импорт", "О приложении",
                )
                // Auto-mode row is shown only in expert mode, as on Android.
                clickDock("Настройки")
                assertTrue(onAllNodesWithText("Внешний вид").fetchSemanticsNodes().isEmpty())
                assertTrue(onAllNodesWithText("Тема оформления").fetchSemanticsNodes().isNotEmpty())
                assertTrue(onAllNodesWithText("Язык").fetchSemanticsNodes().isEmpty())
                onAllNodesWithText("Экспертный").filterToOne(hasClickAction())
                    .performSemanticsAction(SemanticsActions.OnClick)
                settle()
                back()
                for (destination in destinations) {
                    println("navigation: $destination at ${System.currentTimeMillis()}")
                    clickDock("Настройки")
                    clickText(destination)
                    onAllNodesWithText(destination).fetchSemanticsNodes().let {
                        assertTrue(it.isNotEmpty(), "$destination page must render its title")
                    }
                    if (destination == "gfVPN") {
                        onNodeWithText(GfVpnDesktopRuntimeSupport.USER_NOTICE).assertIsDisplayed()
                    }
                    if (destination == "DNS для TUN") {
                        onNodeWithText("Общий DNS для движков ПК-версии, подключённых через policy-TUN.")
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
            onNodeWithText("Открыть настройки движка").assertIsEnabled().performClick()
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
            onNodeWithText("Открыть настройки движка").assertIsEnabled().performClick()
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
    fun `color theme selection persists and is restored by the app root`() {
        withApp {
            clickDock("Настройки")
            onAllNodesWithText(DesktopColorMode.LIGHT.title).filterToOne(isSelectable())
                .performSemanticsAction(SemanticsActions.OnClick)
            settle()
            onAllNodesWithText(DesktopColorMode.LIGHT.title).filterToOne(isSelectable())
                .fetchSemanticsNode().config[SemanticsProperties.Selected].let { assertTrue(it) }
        }

        assertEquals(DesktopColorMode.LIGHT, DesktopPreferencesStore().load().colorMode)

        withApp {
            clickDock("Настройки")
            onAllNodesWithText(DesktopColorMode.LIGHT.title).filterToOne(isSelectable())
                .fetchSemanticsNode().config[SemanticsProperties.Selected].let { assertTrue(it) }
            onAllNodesWithText(DesktopColorMode.DARK.title).filterToOne(isSelectable())
                .fetchSemanticsNode().config[SemanticsProperties.Selected].let { assertTrue(!it) }
        }
    }

    @Test
    @Timeout(value = 300, unit = TimeUnit.SECONDS)
    fun `root routing policy import presents invalid JSON and clears the error after a valid import`() {
        val validPolicyJson = DesktopRoutingPolicyJson.toJson(DesktopRoutingPolicyStore.defaultPolicy())
        withApp {
            clickDock("Туннелирование")
            scrollTo(onNodeWithTag(RoutingPolicyEditorTags.IMPORT)).performClick()
            val importField = scrollTo(onNodeWithTag(RoutingPolicyEditorTags.IMPORT_JSON))
            importField.performTextReplacement("{")
            scrollTo(onNodeWithTag(RoutingPolicyEditorTags.APPLY_IMPORT)).performClick()
            settle()

            onNodeWithText("Routing policy JSON is invalid").assertIsDisplayed()
            importField.performTextReplacement(validPolicyJson)
            scrollTo(onNodeWithTag(RoutingPolicyEditorTags.APPLY_IMPORT)).performClick()
            settle()
            onNodeWithText("Routing policy JSON is invalid").assertDoesNotExist()
        }

        assertEquals(DesktopRoutingPolicyStore.defaultPolicy(), DesktopRoutingPolicyStore().load())
    }

    @Test
    @Timeout(value = 300, unit = TimeUnit.SECONDS)
    fun `root subscription add persists local URL validation failure across app reopen`() {
        withApp {
            clickDock("Настройки")
            clickText("Sing-box")
            onNode(hasSetTextAction() and hasText("Название"))
                .performTextReplacement("Offline subscription")
            onNode(hasSetTextAction() and hasText("URL подписки"))
                .performTextReplacement("file:///no-network")
            clickText("Добавить подписку")
            settle()

            onNodeWithText("Subscription URL must use HTTP or HTTPS.").assertIsDisplayed()
            onNodeWithText("URL подписки некорректен.").assertIsDisplayed()
        }

        val saved = DesktopSubscriptionStore().load().single { it.name == "Offline subscription" }
        assertEquals("file:///no-network", saved.url)
        assertEquals("invalid_url", saved.lastRefreshErrorCode)

        withApp {
            clickDock("Настройки")
            clickText("Sing-box")
            onNodeWithText("Offline subscription").assertIsDisplayed()
            onNodeWithText("URL подписки некорректен.").assertIsDisplayed()
        }
    }

    @Test
    @Timeout(value = 300, unit = TimeUnit.SECONDS)
    fun `root logs refreshes newly appended entries and clears only after confirmation`() {
        val logStore = DesktopLogStore(home.resolve(".config/Ozero/test-desktop.log"))
        logStore.append(DesktopLogStore.Level.INFO, "Fixture", "initial diagnostic entry")
        DesktopAppTestFixture(home, logStore = logStore).use { fixture ->
            runComposeUiTest {
                mainClock.autoAdvance = false
                setContent { fixture.Content() }
                settle()
                clickDock("Настройки")
                clickText("Логи")
                onNodeWithText("initial diagnostic entry").assertIsDisplayed()

                logStore.append(DesktopLogStore.Level.ERROR, "Fixture", "late diagnostic failure")
                onNodeWithText("Обновить").performClick()
                settle()
                onNodeWithText("late diagnostic failure").assertIsDisplayed()

                onNodeWithText("Очистить").performClick()
                onNodeWithText("Очистить журнал?").assertIsDisplayed()
                onNodeWithText("Отмена").performClick()
                settle()
                onNodeWithText("late diagnostic failure").assertIsDisplayed()

                onNodeWithText("Очистить").performClick()
                onNodeWithText("Очистить журнал").performClick()
                settle()
                onNodeWithText("Нет событий для выбранных фильтров.").assertIsDisplayed()
                onNodeWithText("0 / 0").assertIsDisplayed()
                assertTrue(logStore.readRecent().isEmpty())
            }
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
    @Timeout(value = 300, unit = TimeUnit.SECONDS)
    fun `root share link import validates selects and persists only the Sing-box profile identity`() {
        withApp {
            clickDock("Настройки")
            clickText("Sing-box")
            val shareLinks = onNode(hasSetTextAction() and hasText("Ссылки серверов"))
            shareLinks.performTextReplacement("not a supported link")
            clickText("Разобрать ссылки")
            onNodeWithText("Не удалось разобрать текст профиля.").assertIsDisplayed()

            shareLinks.performTextReplacement("trojan://p@trojan.example:443#Trojan")
            clickText("Разобрать ссылки")
            onNodeWithText("Trojan").assertIsDisplayed()
            clickText("Выбрать")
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
}
