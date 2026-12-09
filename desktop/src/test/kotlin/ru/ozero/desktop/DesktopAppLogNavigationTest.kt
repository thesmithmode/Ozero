package ru.ozero.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.filterToOne
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNode
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.unit.dp
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.engines.fptn.FptnDesktopConnection
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime
import ru.ozero.desktop.engines.singbox.SingboxDesktopConnection
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopConnection
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopHostAdapter
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.settings.DesktopLogStore
import ru.ozero.desktop.settings.DesktopRoutingPolicyStore
import ru.ozero.desktop.settings.DesktopTrafficStatsStore
import ru.ozero.desktop.vpn.core.DesktopAutoConnectCoordinator
import ru.ozero.desktop.vpn.linux.LinuxDesktopVpnRuntime

@OptIn(ExperimentalTestApi::class)
class DesktopAppLogNavigationTest {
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
    fun `logs destination refreshes startup event and clears it only after confirmation`() {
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
        val logStore = DesktopLogStore(home.resolve("logs/desktop.log"))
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
                            logStore,
                        )
                    }
                }
                mainClock.advanceTimeBy(600)
                waitForIdle()
                onNode(hasText("Настройки") and hasClickAction()).performClick()
                mainClock.advanceTimeBy(600)
                onAllNodesWithText("Логи").filterToOne(hasClickAction() and !isSelectable())
                    .performSemanticsAction(SemanticsActions.OnClick)
                mainClock.advanceTimeBy(600)
                waitForIdle()
                onNodeWithText("Desktop запущен", substring = true).assertIsDisplayed()

                onNodeWithText("Очистить").performClick()
                onNodeWithText("Очистить журнал?").assertIsDisplayed()
                onNodeWithText("Отмена").performClick()
                mainClock.advanceTimeBy(600)
                onNodeWithText("Desktop запущен", substring = true).assertIsDisplayed()

                onNodeWithText("Очистить").performClick()
                onNodeWithText("Очистить журнал").performClick()
                mainClock.advanceTimeBy(600)
                waitForIdle()
                onNodeWithText("Нет событий для выбранных фильтров.").assertIsDisplayed()
                assertTrue(logStore.readRecent().isEmpty())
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
}
