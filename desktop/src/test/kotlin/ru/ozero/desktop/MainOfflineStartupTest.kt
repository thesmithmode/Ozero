package ru.ozero.desktop

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.fptn.FptnDesktopConnection
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopConnection
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopHostAdapter
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.settings.DesktopFptnTokenStore
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopRoutingPolicyStore
import ru.ozero.desktop.settings.DesktopUserPreferences
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.routing.DesktopRoutingAction
import ru.ozero.desktop.vpn.routing.DesktopRoutingPolicy
import ru.ozero.desktop.vpn.routing.DesktopRoutingRule
import ru.ozero.shared.routingui.RoutingGroupAction

@OptIn(ExperimentalTestApi::class)
internal class MainOfflineStartupTest : MainOrchestrationFixture() {
    private val entered = CountDownLatch(1)
    private val release = CountDownLatch(1)

    private fun ComposeUiTest.cancelStartup() {
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            awaitState { onAllNodesWithContentDescription("Отменить подключение").fetchSemanticsNodes().size == 1 }
            click(onNodeWithContentDescription("Отменить подключение"))
        } finally {
            release.countDown()
        }
        awaitState { onAllNodesWithContentDescription("Подключить VPN").fetchSemanticsNodes().size == 1 }
    }

    @Test
    fun `home cancels an independent WARP start and disposes its late session exactly once`() {
        val slot = localWarpSlot("Pending")
        val closed = AtomicInteger()
        val warp = DesktopWarpConnection(startupOutcomeProvider = { _, _ ->
            entered.countDown()
            check(release.await(20, TimeUnit.SECONDS))
            DesktopWarpConnection.StartupOutcome.Started(AutoCloseable { closed.incrementAndGet() })
        })
        app(fixture = DesktopAppTestFixture(home, warpConnection = warp)) {
            val result = warp.connect(slot.profile, slot.name)
            cancelStartup()
            assertEquals(DesktopWarpConnection.StartupAttemptResult.Cancelled, result.get(5, TimeUnit.SECONDS))
            assertEquals(DesktopWarpConnection.State.STOPPED, warp.snapshot().state)
            assertFalse(warp.snapshot().sessionPresent)
        }
        assertEquals(1, closed.get())
    }

    @Test
    fun `home interrupts standalone URnetwork startup without publishing a failure`() {
        val ur = UrnetworkDesktopConnection(UrnetworkDesktopHostAdapter(home, "test")) {
            entered.countDown()
            release.await(20, TimeUnit.SECONDS)
            throw IOException("offline session")
        }
        app(fixture = DesktopAppTestFixture(home, urNetworkConnection = ur)) {
            val result = CompletableFuture.supplyAsync { ur.connect() }
            cancelStartup()
            assertEquals(UrnetworkDesktopConnection.ConnectResult.CANCELLED, result.get(5, TimeUnit.SECONDS))
            assertEquals(UrnetworkDesktopConnection.State.STOPPED, ur.snapshot().state)
            assertNull(ur.snapshot().failure)
            assertFalse(ur.snapshot().cleanupPending)
        }
    }

    @Test
    fun `home cancels FPTN startup before the runner becomes available`() {
        saveLocalFptnToken()
        val token = checkNotNull(DesktopFptnTokenStore().load()).token
        val fptn = FptnDesktopConnection.forTesting(runnerStarter = { _, _, _, _, _ ->
            entered.countDown()
            release.await(20, TimeUnit.SECONDS)
            throw IOException("offline runner")
        })
        app(fixture = DesktopAppTestFixture(home, fptnConnection = fptn)) {
            val result = fptn.connectEgressAsync(token, token.servers.single(), DesktopUserPreferences().fptnSniDomain)
            cancelStartup()
            assertEquals(FptnDesktopConnection.StartAttemptResult.CANCELLED, result.get(5, TimeUnit.SECONDS))
            assertEquals(DesktopVpnController.State.STOPPED, fptn.snapshot().state)
            assertNull(fptn.snapshot().diagnosticFailure)
        }
    }

    @Test
    fun `home cancellation follows the real FPTN owner until startup is stopped`() {
        saveLocalFptnToken()
        val token = checkNotNull(DesktopFptnTokenStore().load()).token
        val fptn = FptnDesktopConnection.forTesting(runnerStarter = { _, _, _, _, _ ->
            entered.countDown()
            release.await(20, TimeUnit.SECONDS)
            throw IOException("offline runner")
        })
        app(fixture = DesktopAppTestFixture(home, fptnConnection = fptn)) {
            val result = fptn.connectEgressAsync(token, token.servers.single(), DesktopUserPreferences().fptnSniDomain)
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                awaitState { onAllNodesWithContentDescription("Отменить подключение").fetchSemanticsNodes().size == 1 }
                assertEquals(DesktopVpnController.State.STARTING, fptn.snapshot().state)
                onNodeWithText("Подключение…").assertIsDisplayed()
                onNodeWithText("Для отмены нажмите", substring = true).assertDoesNotExist()
                click(onNodeWithContentDescription("Отменить подключение"))
                assertEquals(DesktopVpnController.State.STARTING, fptn.snapshot().state)
                onNodeWithText("Отменяем подключение…").assertDoesNotExist()
            } finally {
                release.countDown()
            }
            assertEquals(FptnDesktopConnection.StartAttemptResult.CANCELLED, result.get(5, TimeUnit.SECONDS))
            awaitState { onAllNodesWithContentDescription("Подключить VPN").fetchSemanticsNodes().size == 1 }
            assertEquals(DesktopVpnController.State.STOPPED, fptn.snapshot().state)
            assertNull(fptn.snapshot().diagnosticFailure)
            onNodeWithText("Отключено").assertIsDisplayed()
        }
    }

    @Test
    fun `failed default routing update blocks startup until a successful retry saves it`() {
        saveLocalFptnToken()
        DesktopPreferencesStore().save(DesktopUserPreferences(languageTag = "ru", manualEngineId = "FPTN"))
        val rule = DesktopRoutingRule(
            "offline", 0, true,
            domains = listOf("node.example"),
            processNames = listOf("browser.exe"),
            action = DesktopRoutingAction.BLOCK,
        )
        val policy = DesktopRoutingPolicy(DesktopRoutingAction.DIRECT, listOf(rule))
        val store = DesktopRoutingPolicyStore()
        store.save(policy)
        val starts = AtomicInteger()
        val fptn = FptnDesktopConnection.forTesting(runnerStarter = { _, _, _, _, _ ->
            starts.incrementAndGet()
            throw IOException("offline runner")
        })
        app(fixture = DesktopAppTestFixture(home, routingPolicyStore = store, fptnConnection = fptn)) { fixture ->
            val networkReads = AtomicInteger()
            runOnIdle {
                renderedState.takeoverRouteSnapshot = { emptySet() }
                renderedState.karingHandover = offlineKaringHandover()
                renderedState.physicalNetwork = {
                    networkReads.incrementAndGet()
                    listOf("offline-test-network")
                }
            }
            fun navigate(tab: DesktopTab) {
                runOnIdle { fixture.navigationState.openTab(tab) }
                settle()
            }
            fun connect() {
                runOnIdle { fixture.navigationState.openTab(DesktopTab.Home) }
                settle()
                click(onNodeWithContentDescription("Подключить VPN"))
            }
            navigate(DesktopTab.SplitTunnel)
            val migrated = store.loadConfig()
            blockWrites(DesktopPaths.current.routingPolicy()) { click("Блокировать") }
            assertEquals(policy, store.load())
            assertEquals(migrated, store.loadConfig())
            runOnIdle { assertFalse(renderedState.routingEditor.valid) }
            connect()
            val routingFailure = "Исправьте ошибки правил маршрутизации перед подключением."
            awaitState {
                !renderedState.autoConnectPending &&
                    renderedState.profileError == "Не удалось подключиться: $routingFailure"
            }
            awaitState { fixture.logStore.readRecent().any { routingFailure in it } }
            awaitMessage("Ошибка")
            onNodeWithText("Ошибка").assertIsDisplayed()
            onNodeWithText(routingFailure).assertDoesNotExist()
            assertEquals(0, starts.get())
            navigate(DesktopTab.SplitTunnel)
            click("Блокировать")
            assertEquals(migrated.copy(finalAction = RoutingGroupAction.Block), store.loadConfig())
            runOnIdle { assertTrue(renderedState.routingEditor.valid) }
            connect()
            val fptnFailure = "Не удалось подключить FPTN. Проверьте настройки и повторите попытку."
            awaitState {
                !renderedState.autoConnectPending && renderedState.profileError == "Не удалось подключиться."
            }
            awaitState { fixture.logStore.readRecent().any { fptnFailure in it } }
            awaitMessage("Ошибка")
            onNodeWithText("Ошибка").assertIsDisplayed()
            onNodeWithText(fptnFailure).assertDoesNotExist()
            assertEquals(1, starts.get())
            assertTrue(networkReads.get() > 0)
        }
    }
}
