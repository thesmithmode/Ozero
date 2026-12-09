package ru.ozero.desktop

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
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
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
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
import ru.ozero.desktop.engines.fptn.FptnDesktopConnection
import ru.ozero.desktop.engines.gfvpn.GfVpnDesktopRuntimeSupport
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime
import ru.ozero.desktop.engines.singbox.SingboxDesktopConnection
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopConnection
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopHostAdapter
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.engines.warp.DesktopWarpSupport
import ru.ozero.desktop.settings.DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX
import ru.ozero.desktop.settings.DESKTOP_ENGINE_SCROLLBAR_TEST_TAG
import ru.ozero.desktop.settings.DESKTOP_TGWSS_BLOCKER_UI
import ru.ozero.desktop.settings.DesktopAppMode
import ru.ozero.desktop.settings.DesktopLogStore
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopRoutingPolicyStore
import ru.ozero.desktop.settings.DesktopSubscriptionGroup
import ru.ozero.desktop.settings.DesktopSubscriptionStore
import ru.ozero.desktop.settings.DesktopTrafficStatsStore
import ru.ozero.desktop.settings.DesktopUserPreferences
import ru.ozero.desktop.vpn.core.DesktopAutoConnectCoordinator
import ru.ozero.desktop.vpn.linux.LinuxDesktopVpnRuntime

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
        val connection = SingboxDesktopConnection()
        val warpConnection = DesktopWarpConnection()
        val routingPolicyStore = DesktopRoutingPolicyStore()
        val policyRuntime = DesktopPolicyRuntime(routingPolicyStore)
        val byeDpiRuntime = LinuxDesktopVpnRuntime()
        val fptnConnection = FptnDesktopConnection()
        val urNetworkConnection = UrnetworkDesktopConnection(
            UrnetworkDesktopHostAdapter(home.resolve(".config/Ozero/urnetwork"), "desktop-test"),
        )
        val autoConnectCoordinator = DesktopAutoConnectCoordinator()
        try {
            runComposeUiTest {
                mainClock.autoAdvance = false
                setContent {
                    Box(Modifier.size(460.dp, 800.dp)) {
                        OzeroDesktopApp(
                            connection,
                            warpConnection,
                            byeDpiRuntime,
                            fptnConnection,
                            DesktopTrafficStatsStore(),
                            autoConnectCoordinator,
                            urNetworkConnection,
                            policyRuntime,
                            routingPolicyStore,
                            DesktopLogStore(),
                        )
                    }
                }
                settle()
                content()
            }
        } finally {
            autoConnectCoordinator.close()
            policyRuntime.stopAndClose()
            connection.stopAndClose()
            warpConnection.stopAndClose()
            byeDpiRuntime.close()
            fptnConnection.stopAndClose()
            urNetworkConnection.stopAndClose()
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
        val connection = SingboxDesktopConnection()
        val warpConnection = DesktopWarpConnection()
        val routingPolicyStore = DesktopRoutingPolicyStore()
        val policyRuntime = DesktopPolicyRuntime(routingPolicyStore)
        val byeDpiRuntime = LinuxDesktopVpnRuntime()
        val fptnConnection = FptnDesktopConnection()
        val urNetworkConnection = UrnetworkDesktopConnection(
            UrnetworkDesktopHostAdapter(home.resolve(".config/Ozero/urnetwork"), "desktop-test"),
        )
        val trafficStatsStore = DesktopTrafficStatsStore()
        val autoConnectCoordinator = DesktopAutoConnectCoordinator()
        val logStore = DesktopLogStore()
        try {
            runComposeUiTest {
                mainClock.autoAdvance = false
                val settingsScroll = ScrollState(0)
                setContent {
                    Box(Modifier.size(460.dp, 800.dp)) {
                        OzeroDesktopApp(
                            connection,
                            warpConnection,
                            byeDpiRuntime,
                            fptnConnection,
                            trafficStatsStore,
                            autoConnectCoordinator,
                            urNetworkConnection,
                            policyRuntime,
                            routingPolicyStore,
                            logStore,
                            settingsScrollState = settingsScroll,
                        )
                    }
                }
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
        } finally {
            autoConnectCoordinator.close()
            policyRuntime.stopAndClose()
            connection.stopAndClose()
            warpConnection.stopAndClose()
            byeDpiRuntime.close()
            fptnConnection.stopAndClose()
            urNetworkConnection.stopAndClose()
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
}
