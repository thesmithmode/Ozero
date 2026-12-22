package ru.ozero.desktop

import androidx.compose.runtime.mutableStateOf
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.engines.byedpi.ByeDpiDesktopCapabilities
import ru.ozero.desktop.engines.fptn.FptnDesktopConnection
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntimeTestTarget
import ru.ozero.desktop.engines.singbox.PolicyTunTarget
import ru.ozero.desktop.engines.singbox.PolicyTunTargetFactory
import ru.ozero.desktop.engines.singbox.SingboxDesktopConnection
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.engines.singbox.desktopPolicyRuntimeFakeRunner
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopConnection
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopHostAdapter
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.settings.DesktopByeDpiSettings
import ru.ozero.desktop.settings.DesktopLogStore
import ru.ozero.desktop.settings.DesktopMasqueSettings
import ru.ozero.desktop.settings.DesktopMasterDnsConfig
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopRoutingEditorState
import ru.ozero.desktop.settings.DesktopRoutingPolicyStore
import ru.ozero.desktop.settings.DesktopTrafficStatsStore
import ru.ozero.desktop.settings.DesktopUserPreferences
import ru.ozero.desktop.vpn.core.DesktopAutoConnectCoordinator
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopProxyEngine
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.core.ProxyEngineSession
import ru.ozero.desktop.vpn.forwarder.SocksEndpoint
import ru.ozero.desktop.vpn.linux.LinuxDesktopVpnRuntime
import ru.ozero.desktop.vpn.linux.LinuxHelperBrokerException
import ru.ozero.shared.routingui.RoutingGroupAction

internal const val POLICY_TEST_SINGBOX_PROFILE =
    """{"inbounds":[{"type":"socks","listen":"127.0.0.1","listen_port":25001}],
        "outbounds":[{"type":"socks","server":"192.0.2.7","server_port":443}]}"""

internal class MainPolicyStartOutcomeMatrixTest : MainOrchestrationFixture() {
    private val events = CopyOnWriteArrayList<String>()
    private val policy by lazy { DesktopRoutingPolicyStore() }
    private var routingState: DesktopRoutingEditorState? = null
    private val routing: DesktopRoutingEditorState
        get() = routingState ?: DesktopRoutingEditorState(policy, "Linux").also { routingState = it }
    private val capabilities = ByeDpiDesktopCapabilities(true, true, true, "")
    private val profile = mutableStateOf<SingboxDesktopProfile?>(null)
    private val preferences = mutableStateOf(DesktopUserPreferences())
    private val masque = mutableStateOf(DesktopMasqueSettings())
    private val dns = mutableStateOf(DesktopMasterDnsConfig())
    private val byeDpi = mutableStateOf(DesktopByeDpiSettings())

    private inner class Engine(
        private val failClose: Boolean = false,
    ) : DesktopProxyEngine, AutoCloseable {
        override val id = "singbox"

        override fun start(configJson: String): ProxyEngineSession {
            events += "start:$configJson"
            return ProxyEngineSession("127.0.0.1", 25001) { events += "session:close" }
        }

        override fun close() {
            events += "engine:close"
            if (failClose) throw IOException("engine cleanup unavailable")
        }
    }

    private val coordinators = CopyOnWriteArrayList<DesktopAutoConnectCoordinator>()

    @AfterEach
    fun closeCoordinators() {
        coordinators.forEach(DesktopAutoConnectCoordinator::close)
    }

    private fun appState(runtime: DesktopPolicyRuntime): DesktopAppState {
        val coordinator = DesktopAutoConnectCoordinator().also(coordinators::add)
        return DesktopAppState(
            SingboxDesktopConnection(),
            DesktopWarpConnection(),
            LinuxDesktopVpnRuntime(),
            FptnDesktopConnection(),
            DesktopTrafficStatsStore(),
            coordinator,
            UrnetworkDesktopConnection(UrnetworkDesktopHostAdapter(home.resolve("urnetwork"), "desktop-test")),
            runtime,
            policy,
            DesktopLogStore(),
            DesktopAppNavigationState(),
            false,
            capabilities,
            routing,
        ).apply {
            takeoverRouteSnapshot = { emptySet() }
            karingHandover = offlineKaringHandover()
            profile = this@MainPolicyStartOutcomeMatrixTest.profile.value
            userPreferences = preferences.value
            masqueSettings = masque.value
            masterDnsConfig = dns.value
            byeDpiSettings = byeDpi.value
        }
    }

    private fun start(
        runtime: DesktopPolicyRuntime,
        engine: DesktopProxyEngine? = null,
        targets: List<PolicyTunTarget> = emptyList(),
    ): CompletableFuture<*> {
        val state = appState(runtime)
        return if (engine == null) {
            state.startPolicyTargets(targets, false, false, false, "1.1.1.1")
        } else {
            state.connectPolicyProxyEngine(
                engine, POLICY_TEST_SINGBOX_PROFILE, listOf("192.0.2.7"), false, engine.id,
                ipv6Enabled = true, dnsServerAddress = "1.1.1.1",
            )
        }
    }

    private fun CompletableFuture<*>.outcome() = get(5, TimeUnit.SECONDS) as DesktopEngineStartOutcome

    @Test
    fun `proxy ownership transfers only once and a rejected replacement cleans up its own engine`() {
        DesktopPolicyRuntime(policy) { desktopPolicyRuntimeFakeRunner(home.resolve("runner"), events) }.use { runtime ->
            assertEquals(DesktopEngineStartOutcome.Started, start(runtime, Engine()).outcome())
            val session = checkNotNull(runtime.currentPolicySession)
            assertEquals("1.1.1.1", session.dnsServerAddress)
            assertEquals(SocksEndpoint("127.0.0.1", 25001), runtime.snapshot().activeProxyEndpoint)
            assertEquals(DesktopEngineStartOutcome.Rejected, start(runtime, Engine()).outcome())
            val failed = start(runtime, Engine(failClose = true)).outcome()
            assertEquals(
                DesktopEngineStartOutcome.Failed(false, "Не удалось закрыть неиспользованный runtime движка."),
                failed,
            )
            assertEquals(1, events.count { it.startsWith("start:") })
            assertEquals(2, events.count { it == "engine:close" })
            assertFalse("session:close" in events)
            assertTrue(runtime.currentPolicySession === session)
            assertTrue(runtime.disconnect().get(5, TimeUnit.SECONDS))
            assertNull(runtime.currentPolicySession)
            assertEquals(DesktopVpnController.State.STOPPED, runtime.snapshot().state)
            val releases = events.filter { it == "session:close" || it == "engine:close" }
            assertEquals(listOf("engine:close", "engine:close", "session:close", "engine:close"), releases)
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `unavailable targets abort before proxy start and report whether disposal succeeded`(failClose: Boolean) {
        assertTrue(routing.setFinal(RoutingGroupAction.engine("warp")))
        DesktopPolicyRuntime(policy) { error("Unexpected classifier") }.use { runtime ->
            val failure = start(runtime, Engine(failClose)).outcome() as DesktopEngineStartOutcome.Failed
            assertEquals(!failClose, failure.cleanupComplete)
            assertTrue(failure.message.contains("unavailable live targets: warp"))
            assertEquals(listOf("engine:close"), events.toList())
            assertNull(runtime.snapshot().engineId)
        }
    }

    @Test
    fun `invalid editor releases supplied resources in reverse order without reaching the classifier`() {
        // An unreadable routing file leaves the editor invalid until a valid config is saved.
        Files.createDirectories(DesktopPaths.current.routingPolicy().parent)
        Files.writeString(DesktopPaths.current.routingPolicy(), "{broken")
        routingState = DesktopRoutingEditorState(policy, "Linux")
        assertFalse(routing.valid)
        val message = "Исправьте ошибки правил маршрутизации перед подключением."
        DesktopPolicyRuntime(policy) { error("Unexpected classifier") }.use { runtime ->
            val expected = DesktopEngineStartOutcome.Failed(true, message)
            assertEquals(expected, start(runtime, Engine()).outcome())
            val targets = listOf(
                DesktopPolicyRuntimeTestTarget("warp", 25001, events),
                DesktopPolicyRuntimeTestTarget("fptn", 25002, events),
            )
            assertEquals(expected, start(runtime, targets = targets).outcome())
            assertEquals(listOf("engine:close", "target:fptn", "target:warp"), events.toList())
            assertEquals(expected.copy(cleanupComplete = false), start(runtime, Engine(failClose = true)).outcome())
            val earlier = DesktopPolicyRuntimeTestTarget("masque", 25004, events)
            val retained = DesktopPolicyRuntimeTestTarget("opera", 25003, events, failFirstClose = true)
            val failedCleanup = start(runtime, targets = listOf(earlier, retained)).outcome()
            assertEquals(expected.copy(cleanupComplete = false), failedCleanup)
            assertEquals(1, earlier.closeCount.get())
            assertEquals(1, retained.closeCount.get())
            retained.close()
            assertEquals(2, retained.closeCount.get())
            assertNull(runtime.snapshot().engineId)
        }
    }

    @Test
    fun `closed classifier reports a rejected bridge whose owner cannot release it`() {
        val runtime = DesktopPolicyRuntime(policy) { error("Unexpected classifier") }
        assertTrue(runtime.stopAndClose())
        val target = DesktopPolicyRuntimeTestTarget("warp", 25001, events, failFirstClose = true)
        val failure = start(runtime, targets = listOf(target)).outcome()
        assertEquals(
            DesktopEngineStartOutcome.Failed(false, "Не удалось закрыть неиспользуемый egress target."),
            failure,
        )
        assertEquals(1, target.closeCount.get())
        target.close()
        assertEquals(2, target.closeCount.get())

        val replacement = DesktopPolicyRuntimeTestTarget("warp", 25002, events)
        val rejected = start(runtime, targets = listOf(replacement)).outcome()
        assertEquals(DesktopEngineStartOutcome.Rejected, rejected)
        assertEquals(1, replacement.closeCount.get())
        assertNull(runtime.currentPolicySession)
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `classifier cancellation releases proxy and bridge resources without publishing failure`(proxy: Boolean) {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        DesktopPolicyRuntime(policy) {
            entered.countDown()
            release.await(15, TimeUnit.SECONDS)
            error("Startup continued after cancellation")
        }.use { runtime ->
            val pending = if (proxy) {
                start(runtime, Engine())
            } else {
                start(runtime, targets = listOf(DesktopPolicyRuntimeTestTarget("warp", 25001, events)))
            }
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                assertTrue(runtime.cancelConnect())
                assertEquals(DesktopEngineStartOutcome.Cancelled, pending.outcome())
            } finally {
                release.countDown()
            }
            val expected = if (proxy) {
                listOf("start:$POLICY_TEST_SINGBOX_PROFILE", "session:close", "engine:close")
            } else {
                listOf("target:warp")
            }
            assertEquals(expected, events.toList())
            assertNull(runtime.snapshot().diagnosticFailure)
            assertEquals(DesktopVpnController.State.STOPPED, runtime.snapshot().state)
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `proxy setup preserves structured route conflict details only for broker failures`(conflict: Boolean) {
        val reason = "Конфликт маршрутов"
        val error = if (conflict) {
            LinuxHelperBrokerException(
                reason,
                errorCode = "ROUTE_CONFLICT",
                conflictInterface = "tun0",
                conflictOwner = "Office",
                handoverManager = "network-manager",
            )
        } else {
            IOException(reason)
        }
        DesktopPolicyRuntime(policy) { throw error }.use { runtime ->
            val failed = start(runtime, Engine()).outcome()
            val outcome = failed as DesktopEngineStartOutcome.Failed
            assertTrue(outcome.cleanupComplete)
            if (conflict) {
                assertTrue(outcome.message.startsWith("Обнаружен конфликт маршрутизации"))
                assertTrue(outcome.message.contains("tun0"))
                assertTrue(outcome.message.contains("Office"))
                assertEquals("ROUTE_CONFLICT", outcome.errorCode)
                assertEquals("tun0", outcome.conflictInterface)
                assertEquals("Office", outcome.conflictOwner)
                assertEquals("network-manager", outcome.handoverManager)
            } else {
                assertEquals(DesktopEngineStartOutcome.Failed(true, reason), outcome)
            }
            assertEquals(listOf("start:$POLICY_TEST_SINGBOX_PROFILE", "session:close", "engine:close"), events.toList())
        }
    }

    @Test
    fun `secondary target planning excludes already prepared engines`() {
        profile.value = SingboxDesktopProfile.parse(cachedSource("Local").profiles.first().profileJson)
        preferences.value = DesktopUserPreferences(operaServerAddress = "node.example,192.0.2.1:443")
        masque.value = DesktopMasqueSettings(saveLocalMasqueProfile())
        dns.value = DesktopMasterDnsConfig("[client]", listOf("192.0.2.1:53"))
        val configured = listOf("byedpi-singbox", "opera", "masque", "masterdns")
        val prepared = setOf("warp", "opera")
        DesktopPolicyRuntime(policy) { error("Unexpected classifier") }.use { runtime ->
            val factories = appState(runtime).configuredProxyTargetFactories(
                configured.toSet() + "warp",
                prepared,
                false,
            )
            assertEquals(configured - prepared, factories.map(PolicyTunTargetFactory::engineId))
        }
    }
}
