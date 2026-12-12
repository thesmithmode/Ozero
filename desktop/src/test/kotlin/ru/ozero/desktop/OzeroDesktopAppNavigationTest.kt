package ru.ozero.desktop

import androidx.compose.foundation.ScrollState
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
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
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runComposeUiTest
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.swing.SwingUtilities
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.engines.gfvpn.GfVpnDesktopRuntimeSupport
import ru.ozero.desktop.engines.warp.DesktopWarpPlatform
import ru.ozero.desktop.engines.warp.DesktopWarpRuntimeState
import ru.ozero.desktop.engines.warp.DesktopWarpRuntimeSupport
import ru.ozero.desktop.settings.DESKTOP_WARP_RUNTIME_TITLE
import ru.ozero.desktop.settings.DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX
import ru.ozero.desktop.settings.DESKTOP_ENGINE_SCROLLBAR_TEST_TAG
import ru.ozero.desktop.settings.DESKTOP_TGWSS_BLOCKER_UI
import ru.ozero.desktop.settings.DesktopAppMode
import ru.ozero.desktop.settings.DesktopColorMode
import ru.ozero.desktop.settings.DesktopEngineOption
import ru.ozero.desktop.settings.DesktopLogStore
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopSplitTunnelMode
import ru.ozero.desktop.settings.DesktopSubscriptionGroup
import ru.ozero.desktop.settings.DesktopSubscriptionStore
import ru.ozero.desktop.settings.DesktopUserPreferences
import ru.ozero.desktop.settings.DesktopRoutingPolicyStore
import ru.ozero.desktop.vpn.routing.DesktopRoutingAction
import ru.ozero.desktop.vpn.routing.DesktopRoutingMatchMode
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
        onAllNodesWithText(text).filterToOne(hasClickAction() and isSelectable())
            .performSemanticsAction(SemanticsActions.OnClick)
        settle()
    }

    private fun ComposeUiTest.back() {
        onNode(hasContentDescription("Назад")).performClick()
        settle()
    }

    private fun withApp(
        splitTunnelScrollState: ScrollState? = null,
        singboxSettingsScrollState: ScrollState? = null,
        warpRuntimeSupport: DesktopWarpRuntimeSupport = windowsWarpSupport(serviceAvailable = false),
        content: ComposeUiTest.() -> Unit,
    ) {
        DesktopAppTestFixture(home).use { fixture ->
            runComposeUiTest {
                mainClock.autoAdvance = false
                val splitTunnelScroll = splitTunnelScrollState ?: ScrollState(0)
                val singboxScroll = singboxSettingsScrollState ?: ScrollState(0)
                setContent {
                    fixture.Content(
                        singboxSettingsScrollState = singboxScroll,
                        splitTunnelScrollState = splitTunnelScroll,
                        warpRuntimeSupport = warpRuntimeSupport,
                    )
                }
                settle()
                content()
            }
        }
    }

    private fun ComposeUiTest.scrollToEnd(scrollState: ScrollState) {
        runOnIdle {
            assertTrue(scrollState.maxValue > 0)
            scrollState.dispatchRawDelta(scrollState.maxValue.toFloat())
        }
        mainClock.advanceTimeBy(100)
    }

    private fun ComposeUiTest.scrollTo(scrollState: ScrollState, node: SemanticsNodeInteraction) {
        repeat(30) {
            if (runCatching { node.assertIsDisplayed() }.isSuccess) return
            val remaining = scrollState.maxValue - scrollState.value
            if (remaining <= 0) return@repeat
            runOnIdle { scrollState.dispatchRawDelta(minOf(240, remaining).toFloat()) }
            mainClock.advanceTimeBy(16)
        }
        node.assertIsDisplayed()
    }

    private fun ComposeUiTest.scrollToStart(scrollState: ScrollState) {
        runOnIdle { scrollState.dispatchRawDelta(-scrollState.value.toFloat()) }
        mainClock.advanceTimeBy(100)
    }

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

    private fun ComposeUiTest.assertEngineChipNavigationBehavior() {
        val warpChip = onNodeWithTag("${DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX}WARP")
        warpChip.assertIsEnabled()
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
                    clickText(if (destination == "Статистика трафика") "История сессий" else destination)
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
        DesktopPreferencesStore().save(DesktopUserPreferences(appMode = DesktopAppMode.EXPERT))
        val splitTunnelScroll = ScrollState(0)
        withApp(splitTunnelScrollState = splitTunnelScroll) {
            clickDock("Туннелирование")
            scrollToEnd(splitTunnelScroll)
            onNodeWithTag(RoutingPolicyEditorTags.IMPORT).performClick()
            settle()
            val importField = onNodeWithTag(RoutingPolicyEditorTags.IMPORT_JSON)
            scrollTo(splitTunnelScroll, importField)
            importField.performTextReplacement("{")
            settle()
            val applyImport = onNodeWithTag(RoutingPolicyEditorTags.APPLY_IMPORT)
            applyImport.assertIsEnabled()
                .performSemanticsAction(SemanticsActions.OnClick)
            settle()

            val invalidJsonError = onNodeWithText("Routing policy JSON is invalid")
            scrollToStart(splitTunnelScroll)
            settle()
            invalidJsonError.assertIsDisplayed()
            scrollTo(splitTunnelScroll, importField)
            importField.performTextReplacement(validPolicyJson)
            applyImport.assertIsEnabled()
                .performSemanticsAction(SemanticsActions.OnClick)
            settle()
            onNodeWithText("Routing policy JSON is invalid").assertDoesNotExist()
        }

        assertEquals(DesktopRoutingPolicyStore.defaultPolicy(), DesktopRoutingPolicyStore().load())
    }

    @Test
    @Timeout(value = 300, unit = TimeUnit.SECONDS)
    fun `routing mode and match groups survive dock transitions and root recreation`() {
        val preferences = DesktopPreferencesStore()
        preferences.save(DesktopUserPreferences(appMode = DesktopAppMode.EXPERT))
        val policies = DesktopRoutingPolicyStore()
        withApp {
            clickDock("Туннелирование")
            onNodeWithText("Обход локальной сети").performSemanticsAction(SemanticsActions.OnClick)
            settle()
            assertEquals(DesktopSplitTunnelMode.BYPASS_LAN, preferences.load().splitTunnelMode)
            onNodeWithTag(RoutingPolicyEditorTags.ADD_RULE).performSemanticsAction(SemanticsActions.OnClick)
            settle()
            val original = policies.load().rules.single()
            assertEquals(DesktopRoutingMatchMode.ALL, original.matchMode)
            clickText("OR")
            assertEquals(original.copy(matchMode = DesktopRoutingMatchMode.ANY), policies.load().rules.single())
            back()
            clickDock("Настройки")
            back()
            clickDock("Туннелирование")
            onNodeWithText("${original.id}:").assertExists()
            clickText("AND")
            assertEquals(original, policies.load().rules.single())
            clickText("OR")
            back()
            onNodeWithTag("power_disc").assertExists()
        }

        withApp {
            clickDock("Туннелирование")
            onNodeWithText("Трафик к локальным и специальным адресам идёт напрямую; публичный трафик — через VPN.")
                .assertExists()
            onNodeWithText("Все приложения").performSemanticsAction(SemanticsActions.OnClick)
            settle()
            assertEquals(DesktopSplitTunnelMode.ALL, preferences.load().splitTunnelMode)
            onNodeWithTag(RoutingPolicyEditorTags.ADD_RULE).performSemanticsAction(SemanticsActions.OnClick)
            settle()
            assertEquals(
                listOf(DesktopRoutingMatchMode.ANY, DesktopRoutingMatchMode.ALL),
                policies.load().rules.map { it.matchMode },
            )
        }
    }

    @Test
    @Timeout(value = 180, unit = TimeUnit.SECONDS)
    fun `routing editor keeps failed changes in memory until group persistence recovers`() {
        DesktopPreferencesStore().save(DesktopUserPreferences(appMode = DesktopAppMode.EXPERT))
        val path = DesktopPaths.current.routingPolicy()
        assertTrue(path.startsWith(home))
        withApp {
            clickDock("Туннелирование")
            Files.createDirectory(path)
            onNodeWithTag(RoutingPolicyEditorTags.ADD_RULE).performSemanticsAction(SemanticsActions.OnClick)
            settle()
            val message = "Routing policy path is not a regular file"
            onNodeWithText(message).assertExists()
            Files.delete(path)
            clickText("OR")
            onNodeWithText(message).assertDoesNotExist()
            val stored = DesktopRoutingPolicyStore().load()
            assertEquals(DesktopRoutingMatchMode.ANY, stored.rules.single().matchMode)

            Files.move(path, path.resolveSibling("original-policy.json"))
            Files.createDirectory(path)
            clickText("AND")
            onNodeWithText(message).assertExists()
            Files.delete(path)
            onNodeWithTag(RoutingPolicyEditorTags.ADD_RULE).performSemanticsAction(SemanticsActions.OnClick)
            settle()
            onNodeWithText(message).assertDoesNotExist()
            val recovered = DesktopRoutingPolicyStore().load().rules
            assertEquals(2, recovered.size)
            assertEquals(stored.rules.single().copy(matchMode = DesktopRoutingMatchMode.ALL), recovered.first())
        }
    }

    @Test
    @Timeout(value = 180, unit = TimeUnit.SECONDS)
    fun `unreadable policy remains untouched across navigation until the first explicit edit`() {
        DesktopPreferencesStore().save(DesktopUserPreferences(appMode = DesktopAppMode.EXPERT))
        val path = DesktopPaths.current.routingPolicy()
        assertTrue(path.startsWith(home))
        Files.writeString(path, "{")
        val message = "Не удалось загрузить правила маршрутизации."
        withApp {
            clickDock("Туннелирование")
            onNodeWithText(message).assertExists()
            onNodeWithText("Правил маршрутизации пока нет").assertExists()
            back()
            clickDock("Туннелирование")
            onNodeWithText(message).assertExists()
            assertEquals("{", Files.readString(path))
            onNodeWithText("Блокировать").performSemanticsAction(SemanticsActions.OnClick)
            settle()
            onNodeWithText(message).assertDoesNotExist()
            assertEquals(DesktopRoutingAction.BLOCK, DesktopRoutingPolicyStore().load().defaultAction)
            onNodeWithText("Напрямую").performSemanticsAction(SemanticsActions.OnClick)
            settle()
            assertEquals(DesktopRoutingAction.DIRECT, DesktopRoutingPolicyStore().load().defaultAction)
            onNodeWithText("Движок").performSemanticsAction(SemanticsActions.OnClick)
            settle()
            assertEquals(DesktopRoutingPolicyStore.defaultPolicy(), DesktopRoutingPolicyStore().load())
        }
    }

    @Test
    @Timeout(value = 300, unit = TimeUnit.SECONDS)
    fun `root subscription add rejects local URL before persisting an entry`() {
        val singboxScroll = ScrollState(0)
        withApp(singboxSettingsScrollState = singboxScroll) {
            clickDock("Настройки")
            clickText("Sing-box")
            val nameField = onNode(hasSetTextAction() and hasText("Название"))
            scrollTo(singboxScroll, nameField)
            nameField.performTextReplacement("Offline subscription")
            val urlField = onNode(hasSetTextAction() and hasText("URL подписки"))
            scrollTo(singboxScroll, urlField)
            urlField.performTextReplacement("file:///no-network")
            val updatedNameField = onNode(hasSetTextAction() and hasText("Offline subscription"))
            val updatedUrlField = onNode(hasSetTextAction() and hasText("file:///no-network"))
            assertEquals(
                "Offline subscription",
                updatedNameField.fetchSemanticsNode().config[SemanticsProperties.EditableText].text,
            )
            assertEquals(
                "file:///no-network",
                updatedUrlField.fetchSemanticsNode().config[SemanticsProperties.EditableText].text,
            )
            settle()
            val addButton = onNodeWithText("Добавить подписку")
            scrollTo(singboxScroll, addButton)
            addButton.assertIsDisplayed().assertIsEnabled().performClick()
            settle()
            val validationError = onNodeWithText("Subscription URL must be a valid HTTP or HTTPS URL")
            scrollTo(singboxScroll, validationError)
            validationError.assertIsDisplayed()
        }

        assertTrue(DesktopSubscriptionStore().load().isEmpty())
    }

    @Test
    @Timeout(value = 300, unit = TimeUnit.SECONDS)
    fun `root logs refreshes newly appended entries and clears only after confirmation`() {
        val logStore = DesktopLogStore(home.resolve(".config/Ozero/test-desktop.log"))
        logStore.append(DesktopLogStore.Level.INFO, "Fixture", "initial diagnostic entry")
        DesktopAppTestFixture(home, logStore = logStore).use { fixture ->
            runComposeUiTest {
                mainClock.autoAdvance = false

                fun awaitLogText(text: String, present: Boolean = true) {
                    waitUntil(timeoutMillis = 10_000) {
                        mainClock.advanceTimeByFrame()
                        onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() == present
                    }
                    if (present) {
                        onNodeWithText(text).assertIsDisplayed()
                    } else {
                        onNodeWithText(text).assertDoesNotExist()
                    }
                }

                fun clickLogAction(text: String) {
                    onNodeWithText(text).assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
                }

                setContent { fixture.Content() }
                settle()
                clickDock("Настройки")
                clickText("Логи")
                awaitLogText("initial diagnostic entry")

                logStore.append(DesktopLogStore.Level.ERROR, "Fixture", "late diagnostic failure")
                clickLogAction("Обновить")
                awaitLogText("late diagnostic failure")

                clickLogAction("Очистить")
                awaitLogText("Очистить журнал?")
                clickLogAction("Отмена")
                awaitLogText("Очистить журнал?", present = false)
                onNodeWithText("late diagnostic failure").assertIsDisplayed()
                assertTrue(logStore.readRecent().any { "late diagnostic failure" in it })

                clickLogAction("Очистить")
                awaitLogText("Очистить журнал?")
                clickLogAction("Очистить журнал")
                awaitLogText("Очистить журнал?", present = false)
                awaitLogText("Нет событий для выбранных фильтров.")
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
            DesktopEngineOption.MASQUE.name to "WARP 2 (MASQUE)",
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
            Triple(DesktopEngineOption.GFVPN.name, "gfVPN", GfVpnDesktopRuntimeSupport.USER_NOTICE),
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
