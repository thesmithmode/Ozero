package ru.ozero.desktop

import androidx.compose.runtime.InternalComposeApi
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.currentComposer
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.tooling.CompositionData
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runComposeUiTest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime
import ru.ozero.desktop.engines.singbox.desktopPolicyRuntimeFakeRunner
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopSplitTunnelMode
import ru.ozero.desktop.settings.DesktopUserPreferences
import ru.ozero.desktop.settings.DesktopWarpProfileStore
import ru.ozero.desktop.engines.warp.DesktopWarpProfile
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.core.LinuxPolicyProbeResult
import ru.ozero.desktop.vpn.linux.LinuxHelperBrokerException

@OptIn(ExperimentalTestApi::class, InternalComposeApi::class)
internal class MainWarpEgressOutcomeMatrixTest : MainOrchestrationFixture() {
    private val events = CopyOnWriteArrayList<String>()
    private lateinit var appState: DesktopAppState
    private var egressOutcome: (DesktopWarpProfile, Boolean) -> DesktopWarpConnection.StartupOutcome = { _, _ ->
        started()
    }
    private val standaloneConsent = AtomicReference(false)
    private val standaloneBypass = AtomicReference<Boolean?>(null)
    private val connection = DesktopWarpConnection(
        startupOutcomeProvider = { profile, bypassLan ->
            standaloneBypass.set(bypassLan)
            egressOutcome(profile, standaloneConsent.get())
        },
        standaloneConsentObserver = { consent -> standaloneConsent.set(consent) },
        egressStartupOutcomeProvider = { profile, consent -> egressOutcome(profile, consent) },
    )
    private val windows = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)
    private val policy by lazy { desktopPolicyTestStore() }
    private val runtime by lazy {
        DesktopPolicyRuntime(policy) { desktopPolicyRuntimeFakeRunner(home.resolve("runner"), events) }
    }
    private val title = "Обнаружен активный VPN через интерфейс tun0 (владелец: Office)"

    private fun started() = DesktopWarpConnection.StartupOutcome.Started(
        session = AutoCloseable { events += "warp:close" },
        interfaceName = "ozero-test",
        upstreamHosts = listOf("198.51.100.11"),
        peerHandshakeConfirmed = true,
    )

    private fun conflict() = LinuxHelperBrokerException(
        "Конфликт маршрутов",
        errorCode = "ROUTE_CONFLICT",
        conflictInterface = "tun0",
        conflictOwner = "Office",
        handoverManager = "network-manager",
    )

    private fun withWarp(
        settings: Boolean = false,
        probe: DesktopPolicyProbe? = DesktopPolicyProbe {
            LinuxPolicyProbeResult.Verified(DesktopIpInfo("192.0.2.7", null, null, null))
        },
        scenario: ComposeUiTest.(DesktopAppTestFixture) -> Unit,
    ) {
        val slot = localWarpSlot("Offline")
        DesktopWarpProfileStore().save(listOf(slot))
        DesktopPreferencesStore().save(
            DesktopUserPreferences(
                selectedServerId = "warp-profile-${slot.id}",
                lastEngineId = "warp",
                manualEngineId = "WARP",
                engineAutoPriority = listOf("WARP"),
            ),
        )
        DesktopAppTestFixture(home, policy, warpConnection = connection, policyRuntime = runtime).use { fixture ->
            if (settings) fixture.navigationState.openHomeDestination(SettingsDestination.Warp)
            runComposeUiTest {
                mainClock.autoAdvance = false
                lateinit var data: CompositionData
                setContent {
                    data = currentComposer.compositionData
                    fixture.Content(
                        policyProbe = probe,
                        warpRuntimeSupport = windowsWarpSupport(serviceAvailable = true),
                    )
                }
                settle()
                appState = runOnIdle {
                    data.rememberedAppState().apply {
                        takeoverRouteSnapshot = { emptySet() }
                        karingHandover = offlineKaringHandover()
                    }
                }
                scenario(fixture)
            }
        }
        assertEquals(slot.id, DesktopWarpProfileStore().load().single().id)
    }

    private fun ComposeUiTest.awaitStandaloneWarp(fixture: DesktopAppTestFixture, bypassLan: Boolean) {
        // ACTIVE_UNVERIFIED is published before startup releases the operation and finalizes the session.
        awaitState {
            fixture.logStore.readRecent().any { "WARP подключён; доступ в интернет пока не проверен." in it }
        }
        val snapshot = connection.snapshot()
        assertFalse(snapshot.operationPending)
        assertEquals(DesktopWarpConnection.State.ACTIVE_UNVERIFIED, snapshot.state)
        assertEquals(bypassLan, standaloneBypass.get())
        assertNull(runtime.currentPolicySession)
    }

    @Test
    fun `explicit connection verifies the WARP bridge and releases it after policy routes`() {
        egressOutcome = { _, consent ->
            events += "request:$consent"
            // No confirmed competing route was observed by the fixture: a normal explicit
            // connection is not permission to disconnect an arbitrary other VPN.
            check(!consent)
            started()
        }
        withWarp { fixture ->
            click(onNodeWithContentDescription("Подключить VPN"))
            if (windows) {
                awaitStandaloneWarp(fixture, bypassLan = false)
            } else {
                awaitState { connection.snapshot().state == DesktopWarpConnection.State.VERIFIED }
                awaitState { runtime.snapshot().state == DesktopVpnController.State.VERIFIED }
                assertEquals("warp", runtime.currentPolicySession?.engineId)
            }
            settle()
            onNodeWithText(title).assertDoesNotExist()
            assertEquals(listOf("request:false"), events.filter { it.startsWith("request:") })
            assertTrue(connection.snapshot().peerHandshakeConfirmed)
            awaitState {
                onAllNodesWithContentDescription("Отключить VPN").fetchSemanticsNodes().size == 1
            }
            click(onNodeWithContentDescription("Отключить VPN"))
            awaitState { runtime.snapshot().state == DesktopVpnController.State.STOPPED }
            awaitState { connection.snapshot().state == DesktopWarpConnection.State.STOPPED }
            assertEquals(DesktopWarpConnection.State.STOPPED, connection.snapshot().state)
            assertFalse(connection.snapshot().sessionPresent)
        }
        assertEquals(1, events.count { it == "warp:close" })
        if (windows) {
            assertFalse("routes:close" in events)
        } else {
            assertTrue(events.indexOf("routes:close") in 0 until events.indexOf("warp:close"))
        }
    }

    @Test
    fun `unreleased WARP startup resource prevents handover until the user cleans up`() {
        egressOutcome = { _, consent ->
            events += "request:$consent"
            DesktopWarpConnection.StartupOutcome.Failed(conflict(), AutoCloseable { events += "cleanup" })
        }
        withWarp {
            click(onNodeWithContentDescription("Подключить VPN"))
            awaitState { connection.snapshot().state == DesktopWarpConnection.State.FAILED }
            onNodeWithText(title).assertDoesNotExist()
            assertTrue(connection.snapshot().sessionPresent)
            awaitState { onAllNodesWithContentDescription("Отключить VPN").fetchSemanticsNodes().size == 1 }
            click(onNodeWithContentDescription("Отключить VPN"))
            awaitState { connection.snapshot().state == DesktopWarpConnection.State.STOPPED }
            assertFalse(connection.snapshot().sessionPresent)
            assertNull(runtime.currentPolicySession)
        }
        assertEquals(listOf("request:false", "cleanup"), events.toList())
    }

    @Test
    fun `cancelling an in-flight WARP startup closes a late egress without starting the classifier`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        egressOutcome = { _, _ ->
            entered.countDown()
            check(release.await(15, TimeUnit.SECONDS))
            started()
        }
        withWarp(settings = false) {
            runOnIdle {
                appState.takeoverRouteSnapshot = { emptySet() }
                appState.karingHandover = offlineKaringHandover()
            }
            click(onNodeWithContentDescription("Подключить VPN"))
            try {
                awaitState { entered.count == 0L }
                awaitState { onAllNodesWithContentDescription("Отменить подключение").fetchSemanticsNodes().size == 1 }
                click(onNodeWithContentDescription("Отменить подключение"))
            } finally {
                release.countDown()
            }
            awaitState { onAllNodesWithContentDescription("Подключить VPN").fetchSemanticsNodes().size == 1 }
            assertNull(runtime.currentPolicySession)
            assertEquals(DesktopWarpConnection.State.STOPPED, connection.snapshot().state)
            assertNull(connection.snapshot().errorMessage)
        }
        assertEquals(listOf("warp:close"), events.toList())
    }

    @Test
    fun `standalone WARP without a probe stays unconfirmed through network change and can stop`() {
        assumeTrue(windows)
        withWarp(settings = false, probe = null) { fixture ->
            click(onNodeWithContentDescription("Подключить VPN"))
            awaitStandaloneWarp(fixture, bypassLan = false)
            awaitMessage("Подключение к WARP…")
            onNodeWithText("Проверка подключения…").assertDoesNotExist()
            onNodeWithContentDescription("Отменить подключение").assertDoesNotExist()
            onNodeWithContentDescription("Отключить VPN").assertIsEnabled()
            val access = appState.homeAccess(null, appState.takeoverBaseline.value)
            val model = appState.homeModel(access, null)
            assertEquals(DesktopHomeAccess.Unconfirmed, access)
            assertEquals(
                DesktopPowerDiscState.Connecting,
                model.session.access.powerState(DesktopPowerDiscState.Connecting),
            )
            assertEquals(
                OzeroDesktopBackdropState.Connecting,
                desktopHomeBackdropState(
                    appState.connectionSnapshot, appState.warpConnectionSnapshot, appState.proxyConnectionSnapshot,
                    appState.byeDpiState, access,
                ),
            )
            assertEquals(DesktopVpnController.State.STOPPED, model.session.connection.snapshot.state)
            assertEquals("WARP", model.session.otherSession.label)
            assertEquals(DesktopPowerAction.STOP_OTHER, model.powerAction())
            runOnIdle { fixture.navigationState.openHomeDestination(SettingsDestination.Warp) }
            settle()
            onNodeWithText("Состояние: Доступ в интернет не подтверждён").assertDoesNotExist()
            runOnIdle { fixture.navigationState.openTab(DesktopTab.Home) }
            settle()
            val generation = checkNotNull(connection.activeNetworkGuardGeneration())
            assertTrue(connection.markPhysicalNetworkChanged(generation))
            awaitState { appState.warpConnectionSnapshot.errorMessage?.contains("Сеть изменилась") == true }
            awaitMessage("Подключение к WARP…")
            assertEquals(DesktopWarpConnection.State.ACTIVE_UNVERIFIED, connection.snapshot().state)
            click(onNodeWithContentDescription("Отключить VPN"))
            awaitState { connection.snapshot().state == DesktopWarpConnection.State.STOPPED }
            awaitMessage("Отключено")
            onNodeWithText("Доступ в интернет не подтверждён").assertDoesNotExist()
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `verification failure and cancellation release only the WARP attempt being checked`(cancel: Boolean) {
        val result = CompletableDeferred<LinuxPolicyProbeResult>()
        egressOutcome = { _, _ -> started() }
        val probe = DesktopPolicyProbe { session ->
            events += "probe:${session.engineId}"
            result.await()
        }
        withWarp(settings = false, probe = probe) { fixture ->
            click(onNodeWithContentDescription("Подключить VPN"))
            if (windows) {
                awaitStandaloneWarp(fixture, bypassLan = false)
                if (cancel) {
                    result.cancel()
                } else {
                    result.complete(LinuxPolicyProbeResult.Verified(DesktopIpInfo("192.0.2.7", null, null, null)))
                }
                settle()
                assertFalse("probe:warp" in events)
                assertEquals(DesktopWarpConnection.State.ACTIVE_UNVERIFIED, connection.snapshot().state)
                awaitState { onAllNodesWithContentDescription("Отключить VPN").fetchSemanticsNodes().size == 1 }
                click(onNodeWithContentDescription("Отключить VPN"))
                awaitState { connection.snapshot().state == DesktopWarpConnection.State.STOPPED }
                onNodeWithText("192.0.2.7").assertDoesNotExist()
                return@withWarp
            }
            awaitState { "probe:warp" in events }
            assertEquals(DesktopWarpConnection.State.ACTIVE_UNVERIFIED, connection.snapshot().state)
            if (cancel) {
                click(onNodeWithContentDescription("Отменить подключение"))
            } else {
                result.complete(LinuxPolicyProbeResult.Failed("Сбой проверки WARP"))
                awaitState { fixture.logStore.readRecent().any { "Не удалось подключиться: Сбой проверки WARP" in it } }
            }
            awaitState { runtime.snapshot().state == DesktopVpnController.State.STOPPED }
            awaitState { connection.snapshot().state == DesktopWarpConnection.State.STOPPED }
            result.complete(LinuxPolicyProbeResult.Verified(DesktopIpInfo("192.0.2.7", null, null, null)))
            settle()
            assertNull(runtime.currentPolicySession)
            onNodeWithText("192.0.2.7").assertDoesNotExist()
        }
        assertEquals(1, events.count { it == "warp:close" })
        assertEquals(if (windows) 0 else 1, events.count { it == "routes:close" })
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `disconnect immediately after verification removes policy routes before the WARP bridge`(fromHome: Boolean) {
        val slot = localWarpSlot("Offline")
        DesktopWarpProfileStore().save(listOf(slot))
        policy.saveConfig(policy.loadConfig().copy(privateDirect = true))
        DesktopAppTestFixture(home, policy, warpConnection = connection, policyRuntime = runtime).use { fixture ->
            // Render before the next connection monitor tick publishes the policy owner.
            val state = fixture.contentState().apply {
                warpRuntimeSupport = windowsWarpSupport(serviceAvailable = true)
                userPreferences = userPreferences.copy(
                    splitTunnelMode = DesktopSplitTunnelMode.BYPASS_LAN,
                    manualEngineId = "WARP",
                    warpTransportId = "WARP",
                )
                policyProbe = DesktopPolicyProbe {
                    LinuxPolicyProbeResult.Verified(DesktopIpInfo("192.0.2.7", null, null, null))
                }
            }
            runComposeUiTest {
                mainClock.autoAdvance = false
                setContent {
                    state.coroutineScope = rememberCoroutineScope()
                    // Deliver only the WARP event. The periodic aggregate tick has not
                    // yet published the policy proxy when the user asks to disconnect.
                    LaunchedEffect(state.connectionMonitor) {
                        launch(Dispatchers.Default) { state.connectionMonitor.collectWarpState() }
                        state.connectionMonitor.snapshots.collect { state.warpConnectionSnapshot = it.warp }
                    }
                    state.DesktopAppContent()
                }
                settle()
                click(onNodeWithContentDescription("Подключить VPN"))
                val expectedState = if (windows) {
                    DesktopWarpConnection.State.ACTIVE_UNVERIFIED
                } else {
                    DesktopWarpConnection.State.VERIFIED
                }
                awaitState { state.warpConnectionSnapshot.state == expectedState }
                if (windows) {
                    awaitStandaloneWarp(fixture, bypassLan = true)
                    assertFalse(fixture.logStore.readRecent().any { "Доступ в интернет проверен." in it })
                } else {
                    awaitState { fixture.logStore.readRecent().any { "Доступ в интернет проверен." in it } }
                    assertEquals("warp", runtime.currentPolicySession?.engineId)
                }
                assertNull(state.proxyConnectionSnapshot.engineId)
                if (!fromHome) {
                    runOnIdle { fixture.navigationState.openHomeDestination(SettingsDestination.Warp) }
                    settle()
                    click(onNodeWithContentDescription("Назад"))
                }
                awaitState { onAllNodesWithContentDescription("Отключить VPN").fetchSemanticsNodes().size == 1 }
                click(onNodeWithContentDescription("Отключить VPN"))
                assertNull(runtime.currentPolicySession)
                awaitState { runtime.snapshot().state == DesktopVpnController.State.STOPPED }
                awaitState { connection.snapshot().state == DesktopWarpConnection.State.STOPPED }
                assertEquals(DesktopWarpConnection.State.STOPPED, connection.snapshot().state)
            }
        }
        assertEquals(1, events.count { it == "warp:close" })
        if (windows) {
            assertFalse("routes:close" in events)
        } else {
            assertTrue(events.indexOf("routes:close") in 0 until events.indexOf("warp:close"))
        }
    }

    @Test
    fun `a positive probe cannot finalize a WARP bridge lost during verification`() {
        val probes = AtomicInteger()
        val probe = DesktopPolicyProbe {
            probes.incrementAndGet()
            connection.closeEgressSession()
            LinuxPolicyProbeResult.Verified(DesktopIpInfo("192.0.2.7", null, null, null))
        }
        withWarp(probe = probe) { fixture ->
            click(onNodeWithContentDescription("Подключить VPN"))
            if (windows) {
                awaitStandaloneWarp(fixture, bypassLan = false)
                assertEquals(0, probes.get())
                connection.closeEgressSession()
                awaitState { connection.snapshot().state == DesktopWarpConnection.State.STOPPED }
                settle()
                assertFalse(fixture.logStore.readRecent().any { "Доступ в интернет проверен." in it })
                return@withWarp
            }
            val failure = "Подключение было остановлено до завершения запуска. " +
                "Проверьте журнал и повторите подключение."
            assertHomeFailure(failure, appState)
            assertEquals(DesktopWarpConnection.State.STOPPED, connection.snapshot().state)
            assertNull(runtime.currentPolicySession)
            assertTrue(fixture.logStore.readRecent().any { "Active VPN session verification failed" in it })
            assertFalse(fixture.logStore.readRecent().any { "Доступ в интернет проверен." in it })
        }
        assertEquals(1, events.count { it == "warp:close" })
        assertEquals(if (windows) 0 else 1, events.count { it == "routes:close" })
    }

    @Test
    fun `closed WARP connection rejects the attempt without creating a classifier`() {
        assertTrue(connection.stopAndClose())
        withWarp {
            runOnIdle {
                appState.takeoverRouteSnapshot = { emptySet() }
                appState.karingHandover = offlineKaringHandover()
            }
            click(onNodeWithContentDescription("Подключить VPN"))
            try {
                assertHomeFailure("Протокол не запустился: состояние сеанса изменилось.", appState)
            } catch (failure: AssertionError) {
                val snapshot = connection.snapshot()
                throw AssertionError(
                    "WARP rejection did not reach the home screen. " +
                        "pending=${appState.autoConnectPending}, error=${appState.profileError}, " +
                        "state=${snapshot.state}, operationPending=${snapshot.operationPending}, " +
                        "policy=${runtime.snapshot().state}",
                    failure,
                )
            }
            assertNull(runtime.currentPolicySession)
            assertTrue(events.isEmpty())
        }
    }
}
