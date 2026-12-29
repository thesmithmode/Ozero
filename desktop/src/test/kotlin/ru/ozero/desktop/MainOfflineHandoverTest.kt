package ru.ozero.desktop

import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.fptn.DesktopFptnEgressTarget
import ru.ozero.desktop.engines.fptn.FptnDesktopConnection
import ru.ozero.desktop.engines.fptn.FptnRunnerSession
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopRoutingPolicyStore
import ru.ozero.desktop.settings.DesktopUserPreferences
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.linux.LinuxHelperBrokerException
import ru.ozero.desktop.vpn.routing.RoutePlan

@OptIn(ExperimentalTestApi::class)
internal class MainOfflineHandoverTest : MainOrchestrationFixture() {
    @Test
    fun `a route conflict can be declined then explicitly retried without overlapping starts`() {
        val attempts = AtomicInteger()
        val release = CountDownLatch(1)
        val policy = desktopPolicyTestStore()
        val events = CopyOnWriteArrayList<String>()
        val runtime = conflictRuntime(policy, attempts, release)
        saveLocalFptnToken()
        val fptn = bridgeConnection(events)
        val fixture = DesktopAppTestFixture(home, policy, policyRuntime = runtime, fptnConnection = fptn)
        DesktopPreferencesStore().save(DesktopUserPreferences(languageTag = "ru", engineAutoPriority = listOf("FPTN")))
        val state = fixture.contentState().apply {
            configureTestHandoverRoute()
            physicalNetwork = { listOf("fixture-network") }
        }
        fixture.use {
            runComposeUiTest {
                mainClock.autoAdvance = false
                setContent {
                    state.coroutineScope = rememberCoroutineScope()
                    state.DesktopAppContent()
                }
                settle()
                declineAndRetry(state, attempts, events, release)
                val reason = "Не удалось выполнить операцию VPN. Подробности и причина ошибки доступны в журнале."
                awaitState { !state.handoverRetryInProgress && state.handoverRetryError == reason }
                assertEquals("Ошибка повторного запуска.", runtime.snapshot().diagnosticFailure?.message)
                awaitMessage(reason)
                onNodeWithText(reason).assertIsDisplayed()
                onNodeWithText("Ошибка повторного запуска.").assertDoesNotExist()
                click(DECLINE)
                assertTrue(onAllNodesWithText(TITLE).fetchSemanticsNodes().isEmpty())
                awaitMessage("Ошибка")
                onNodeWithText("Ошибка").assertIsDisplayed()
                assertEquals(DesktopVpnController.State.STOPPED, fptn.snapshot().state)
                assertFalse(fptn.snapshot().operationPending)
                assertEquals(3, attempts.get())
                assertEquals(List(3) { listOf("prepare", "routes", "tun") }.flatten(), events.toList())
            }
        }
    }

    private fun conflictRuntime(
        policy: DesktopRoutingPolicyStore,
        attempts: AtomicInteger,
        release: CountDownLatch,
    ) = DesktopPolicyRuntime(policy) {
        if (attempts.incrementAndGet() <= 2) {
            throw LinuxHelperBrokerException(
                "Конфликт маршрутов",
                errorCode = "ROUTE_CONFLICT",
                conflictInterface = "tun0",
                conflictOwner = "Office",
                handoverManager = "network-manager",
            )
        }
        check(release.await(15, TimeUnit.SECONDS))
        throw IOException("Ошибка повторного запуска.")
    }

    private fun bridgeConnection(events: CopyOnWriteArrayList<String>) = FptnDesktopConnection.forTesting(
        tunInterfaceExists = { true },
        resolveServerIpv4 = { "192.0.2.3" },
        runnerStarter = { _, _, _, _, mode ->
            check(mode == FptnDesktopConnection.RoutingMode.EGRESS_ONLY)
            events += "prepare"
            val process = BridgeProcess()
            FptnRunnerSession(
                process, "".reader().buffered(), process.outputStream,
                AutoCloseable { events += "routes" },
                AutoCloseable { events += "tun" },
                Files.createTempDirectory(home, "bridge"),
                DesktopFptnEgressTarget(
                    RoutePlan.FPTN_WINDOWS_INTERFACE, listOf("10.0.0.2/32"), 1400,
                    listOf("192.0.2.3"), null, CompletableFuture.completedFuture(Unit),
                    CompletableFuture(), process::isAlive, { true },
                ),
            )
        },
    )

    private fun ComposeUiTest.declineAndRetry(
        state: DesktopAppState,
        attempts: AtomicInteger,
        events: CopyOnWriteArrayList<String>,
        release: CountDownLatch,
    ) {
        runOnIdle { state.autoConnectDesktopEngine() }
        awaitMessage(TITLE)
        click(DECLINE)
        onNodeWithText(TITLE).assertDoesNotExist()
        assertEquals(1, attempts.get())
        assertEquals(listOf("prepare", "routes", "tun"), events.toList())
        runOnIdle { state.autoConnectDesktopEngine() }
        awaitMessage(TITLE)
        try {
            if (System.getProperty("os.name").startsWith("Linux", ignoreCase = true)) {
                // Linux FPTN does not carry an identity-bound handover yet.
                onNodeWithText("Отключить и продолжить").assertDoesNotExist()
                click("Повторить")
            } else {
                onNodeWithText("Повторить").assertDoesNotExist()
                click("Отключить и продолжить")
            }
            awaitState { attempts.get() == 3 }
            onNodeWithText(DECLINE).assertDoesNotExist()
            onNodeWithText("Отменить подключение").assertIsEnabled()
            onNode(hasText("Подключение…") and hasClickAction()).assertIsNotEnabled()
        } finally {
            release.countDown()
        }
    }

    private class BridgeProcess : Process() {
        private val exit = CompletableFuture<Process>()
        override fun getOutputStream() = ByteArrayOutputStream()
        override fun getInputStream(): InputStream = InputStream.nullInputStream()
        override fun getErrorStream(): InputStream = InputStream.nullInputStream()
        override fun onExit() = exit
        override fun isAlive() = !exit.isDone
        override fun destroy() {
            exit.complete(this)
        }
        override fun exitValue(): Int = if (isAlive) throw IllegalThreadStateException() else 0
        override fun waitFor(): Int {
            destroy()
            return 0
        }
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
            destroy()
            return true
        }
    }
}

private const val TITLE = "Обнаружен активный VPN через интерфейс tun0 (владелец: Office)"
private const val DECLINE = "Оставить как есть"
