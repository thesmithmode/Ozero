package ru.ozero.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithContentDescription
import java.io.IOException
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.CopyOnWriteArrayList
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime
import ru.ozero.desktop.engines.urnetwork.ManagedUrnetworkTunnel
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopConnection
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopHostAdapter
import ru.ozero.desktop.engines.urnetwork.UrnetworkTunnelFactory
import ru.ozero.desktop.settings.DesktopAppMode
import ru.ozero.desktop.settings.DesktopLogStore
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopRoutingPolicyStore
import ru.ozero.desktop.settings.DesktopSplitTunnelMode
import ru.ozero.desktop.settings.DesktopSubscriptionStore
import ru.ozero.desktop.settings.DesktopUserPreferences
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.core.PacketTunnelDevice
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBroker
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBrokerClient
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBrokerTest.FakeBrokerProcess
import ru.ozero.desktop.vpn.routing.LinuxRouteConfigurator

@OptIn(ExperimentalTestApi::class)
internal class MainOfflinePreflightMatrixTest : MainOrchestrationFixture() {
    @Test
    fun `a duplicate launch logs a warning while the existing instance retains the lock`() {
        assumeTrue(System.getenv("OZERO_WINDOWS_HEALTHCHECK_STAGE") == null)
        val lock = DesktopPaths.current.log().resolveSibling("ozero-single-instance.lock")
        check(lock.startsWith(home))
        val handler = Thread.getDefaultUncaughtExceptionHandler()
        checkNotNull(DesktopSingleInstanceLock.acquire(lock)).use {
            try {
                main(emptyArray())
                val warning = DesktopLogStore().readRecent().single { "Ozero уже запущен в другом окне." in it }
                assertTrue("WARN" in warning)
                assertNull(DesktopSingleInstanceLock.acquire(lock))
            } finally {
                Thread.setDefaultUncaughtExceptionHandler(handler)
            }
        }
        checkNotNull(DesktopSingleInstanceLock.acquire(lock)).close()
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `a single close failure is preserved whether it belongs to the engine or its runtime`(engineFails: Boolean) {
        val events = mutableListOf<String>()
        val failure = IOException("synthetic close failure")
        val close = Class.forName("ru.ozero.desktop.MainKt").declaredMethods.single {
            it.name == "closeOwnedSingboxResources"
        }.apply { isAccessible = true }
        val closeEngine: () -> Unit = {
            events += "engine"
            if (engineFails) throw failure
        }
        val closeRuntime: () -> Unit = {
            events += "runtime"
            if (!engineFails) throw failure
        }
        val wrapper = assertThrows(InvocationTargetException::class.java) {
            close.invoke(null, closeEngine, closeRuntime)
        }
        assertSame(failure, wrapper.cause?.cause)
        assertTrue(failure.suppressed.isEmpty())
        assertEquals(listOf("engine", "runtime"), events)
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `a cached profile without a final proxy route cannot start either chain mode`(withByeDpi: Boolean) {
        val group = cachedSource("Offline")
        val (selected, wrapper) = group.profiles
        DesktopSubscriptionStore().save(listOf(group))
        val preferences = DesktopUserPreferences(
            appMode = DesktopAppMode.EXPERT,
            manualEngineId = "SINGBOX",
            lastEngineId = "singbox",
            selectedServerId = "sb-${selected.id}",
            singboxChainProfileIds = listOf(wrapper.id),
            desktopProxyChainEnabled = withByeDpi,
            splitTunnelMode = DesktopSplitTunnelMode.BYPASS_LAN,
        )
        DesktopPreferencesStore().save(preferences)
        val policy = DesktopRoutingPolicyStore()
        val runtime = DesktopPolicyRuntime(policy) { error("Unusable profile reached the classifier") }
        assertTrue(runtime.stopAndClose())
        app(fixture = DesktopAppTestFixture(home, policy, policyRuntime = runtime)) { fixture ->
            click(onNodeWithContentDescription("Подключить VPN"))
            awaitState {
                fixture.logStore.readRecent().any { "Не удалось собрать цепочку sing-box из выбранных профилей." in it }
            }
            assertEquals(DesktopVpnController.State.STOPPED, runtime.snapshot().state)
            assertNull(runtime.snapshot().diagnosticFailure)
            assertEquals(preferences, DesktopPreferencesStore().load())
            assertEquals(listOf(group), DesktopSubscriptionStore().load())
        }
    }

    @Test
    fun `rejected URnetwork handoff closes its prepared tunnel and returns the same helper lease`() {
        assumeTrue(System.getProperty("os.name").startsWith("Linux", ignoreCase = true))
        assumeTrue(UrnetworkDesktopHostAdapter.isSupportedPlatform())
        val events = CopyOnWriteArrayList<String>()
        val process = FakeBrokerProcess()
        val broker = LinuxHelperSessionBrokerClient(
            launchBroker = { process },
            expectedUid = { 1000L },
            startupTimeoutMillis = 2_000,
            defaultRequestTimeoutMillis = 2_000,
        )
        val host = UrnetworkDesktopHostAdapter(
            home, "test",
            routeConfigurator = LinuxRouteConfigurator(),
            tunnelFactory = UrnetworkTunnelFactory {
                events += "open"
                val device = object : PacketTunnelDevice {
                    override val name = "ozero-urnet"
                    override fun readPacket(): ByteArray? = null
                    override fun writePacket(packet: ByteArray) = Unit
                    override fun close() {
                        events += "close"
                    }
                }
                ManagedUrnetworkTunnel(device) { events += "cleanup" }
            },
            endpointResolver = { listOf("198.51.100.9") },
        )
        val connection = UrnetworkDesktopConnection(host)
        val policy = DesktopRoutingPolicyStore()
        val runtime = DesktopPolicyRuntime(policy) { error("Closed classifier must never start") }
        assertTrue(runtime.stopAndClose())
        DesktopPreferencesStore().save(
            DesktopUserPreferences(
                engineAutoPriority = listOf("URNETWORK"),
                urNetworkTermsAccepted = true,
                ipv6Enabled = true,
                splitTunnelMode = DesktopSplitTunnelMode.BYPASS_LAN,
            ),
        )
        LinuxHelperSessionBroker.installClientForPackageSmoke(broker).use {
            broker.use {
                val fixture =
                    DesktopAppTestFixture(home, policy, urNetworkConnection = connection, policyRuntime = runtime)
                app(fixture = fixture) {
                    click(onNodeWithContentDescription("Подключить VPN"))
                    awaitState { events.size == 3 && !connection.snapshot().cleanupPending }
                    assertEquals(UrnetworkDesktopConnection.State.STOPPED, connection.snapshot().state)
                    assertFalse(runtime.snapshot().operationPending)
                    assertNull(runtime.currentPolicySession)
                }
                val requests = process.requestBytes.toByteArray().toString(Charsets.UTF_8)
                    .lineSequence().filter(String::isNotBlank).map(::JSONObject).toList()
                assertEquals(listOf("start", "stop"), requests.map { it.getString("operation") })
                assertEquals(requests.first().getString("leaseId"), requests.last().getString("leaseId"))
                assertEquals("urnetwork-tun", requests.first().getJSONObject("payload").getString("mode"))
            }
        }
        assertEquals(listOf("open", "close", "cleanup"), events.toList())
    }
}
