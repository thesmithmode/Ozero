package ru.ozero.desktop

import java.io.ByteArrayInputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.engines.byedpi.ByeDpiDesktopCapabilities
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Runtime
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Settings
import ru.ozero.desktop.engines.masque.MasqueTransport
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.settings.DesktopGfVpnController
import ru.ozero.desktop.settings.DesktopGfVpnSettingsStore
import ru.ozero.desktop.settings.DesktopMasqueSettings
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopRouteConflictPrompt
import ru.ozero.desktop.vpn.core.DesktopVpnHandoverManager
import ru.ozero.desktop.vpn.core.KARING_DISCONNECT_TIMEOUT_MESSAGE
import ru.ozero.desktop.vpn.core.KaringHandover
import ru.ozero.desktop.vpn.core.cancelKaringHandover
import ru.ozero.desktop.vpn.core.finishKaringHandover
import ru.ozero.desktop.vpn.core.startWithKaringHandover

/** Routes and starts are fixtures; no Karing application, engine process or Internet traffic is exercised. */
@EnabledOnOs(OS.LINUX)
internal class MainKaringFixtureEngineSafetyTest : MainDesktopActionFixture() {
    override val capabilities = ByeDpiDesktopCapabilities(true, true, true, "fixture")

    override fun createGfVpnController(store: DesktopGfVpnSettingsStore) = DesktopGfVpnController(
        store = store,
        runtime = {
            GfVpnV2Runtime(
                resourceOpener = { ByteArrayInputStream(byteArrayOf(1)) },
                createWorkspace = { error("No engine may start in this fixture") },
                osName = "Linux",
                architecture = "amd64",
            )
        },
        resolveIpv4 = { error("Unexpected DNS lookup") },
        resolveDual = { error("Unexpected DNS lookup") },
    )

    private val karing = DesktopVpnRouteOwner("fixture0", "karing", 7)
    private val replacement = DesktopVpnRouteOwner("fixture1", "other", 8)

    private enum class AfterDisconnect { RETAINED, REPLACED, CANCELLED, RELEASED }

    private fun configure(engine: String, mode: AfterDisconnect): Pair<DesktopAppState, FixtureRoutes> {
        saveLocalFptnToken()
        val masque = saveLocalMasqueProfile()
        val state = desktop
        val slot = localWarpSlot("Fixture")
        state.warpProfiles = listOf(slot)
        state.preferredWarpProfileId = slot.id
        state.warpRuntimeSupport = windowsWarpSupport(serviceAvailable = true)
        val transport = if (engine == "MASQUE-H3") MasqueTransport.H3 else MasqueTransport.H2
        state.masqueSettings = DesktopMasqueSettings(masque, transport)
        state.profile = SingboxDesktopProfile.parse(POLICY_TEST_SINGBOX_PROFILE)
        state.gfVpnSettings = GfVpnV2Settings(manualLinks = "trojan://fixture@192.0.2.1:443#fixture")
        state.userPreferences = state.userPreferences.copy(
            urNetworkTermsAccepted = true,
            singboxAutoSelect = false,
            desktopProxyChainEnabled = false,
        )
        val engineId = engine.substringBefore('-')
        val routes = FixtureRoutes(engineId, mode)
        state.takeoverRouteSnapshot = { routes.snapshot() }
        state.karingHandover = routes.handover
        assertNull(state.karingStartupSetupFailure(engineId), "Fixture configuration for $engine")
        return state to routes
    }

    private inner class FixtureRoutes(private val engine: String, private val mode: AfterDisconnect) {
        private val owner = AtomicReference<DesktopVpnRouteOwner?>(karing)
        val commands = CopyOnWriteArrayList<Boolean>()
        val emptyObservations = AtomicInteger()
        fun userStartsKaring() {
            owner.set(karing)
        }
        fun snapshot(): Set<DesktopVpnRouteOwner> = owner.get()?.let(::setOf) ?: emptySet<DesktopVpnRouteOwner>().also {
            emptyObservations.incrementAndGet()
        }
        val handover = KaringHandover(
            linuxPreflight = { karing.takeIf { owner.get() == karing } },
            snapshot = ::snapshot,
            send = { connect ->
                commands += connect
                if (connect) {
                    owner.set(karing)
                } else {
                    when (mode) {
                        AfterDisconnect.RETAINED -> Unit
                        AfterDisconnect.RELEASED -> owner.set(null)
                        AfterDisconnect.REPLACED -> owner.set(replacement)
                        AfterDisconnect.CANCELLED -> {
                            owner.set(null)
                            check(cancelKaringHandover(engine))
                        }
                    }
                }
                true
            },
            windows = { false },
            pause = {},
        )
    }

    @ParameterizedTest(name = "{0}: fixture release precedes simulated engine start")
    @ValueSource(
        strings = ["WARP", "FPTN", "URNETWORK", "SINGBOX", "BYEDPI", "OPERA", "MASQUE-H2", "MASQUE-H3", "GFVPN"],
    )
    fun `fixture route is absent before simulated engine start`(engine: String) = runBlocking {
        val (state, routes) = configure(engine, AfterDisconnect.RELEASED)
        val engineId = engine.substringBefore('-')
        val policyId = state.desktopPolicyEngineIdForAttempt(engineId)
        val expectedPolicyId = engineId.lowercase()
        assertEquals(expectedPolicyId, policyId)
        assertTrue(requiresDesktopSystemVpn(engineId, policyId, linux = true, byeDpiFullTunnelAvailable = true))
        var starts = 0
        val outcome = startWithKaringHandover(
            consent = true,
            systemVpn = true,
            engineId = engineId,
            handover = routes.handover,
            validateBeforeHandover = {
                state.karingStartupSetupFailure(engineId) ?: policyId?.let { state.karingPolicySetupFailure(it) }
            },
        ) {
            assertTrue(routes.emptyObservations.get() >= 2, "$engine: route release was not observed twice")
            assertEquals(emptySet<DesktopVpnRouteOwner>(), routes.snapshot(), "$engine: route at start")
            assertEquals(listOf(false), routes.commands.toList())
            starts++
            // This callback is a simulated engine; it does not transfer packets.
            DesktopEngineStartOutcome.Started
        }
        assertEquals(DesktopEngineStartOutcome.Started, outcome)
        assertEquals(1, starts)
        finishKaringHandover(handover = routes.handover)
        assertEquals(listOf(false), routes.commands.toList())
        assertEquals(emptySet<DesktopVpnRouteOwner>(), routes.snapshot())
    }

    @ParameterizedTest(name = "{0}: explicit Karing retry reaches route revalidation")
    @ValueSource(
        strings = ["WARP", "FPTN", "URNETWORK", "SINGBOX", "BYEDPI", "OPERA", "MASQUE-H2", "MASQUE-H3", "GFVPN"],
    )
    fun `confirmed prompt retry respects retained Karing route`(engine: String) {
        val (state, routes) = configure(engine, AfterDisconnect.RETAINED)
        val engineId = engine.substringBefore('-')
        val prompt = DesktopRouteConflictPrompt(
            engineId, karing.interfaceName, "karing", DesktopVpnHandoverManager.KARING, karing, 1,
        )
        assertTrue(state.canAutomaticallyHandover(prompt), engine)
        val result = state.retryDesktopHandover(prompt).get(5, TimeUnit.SECONDS)
        assertTrue(result is DesktopEngineStartOutcome.Failed, "$engine: $result")
        assertEquals(KARING_DISCONNECT_TIMEOUT_MESSAGE, (result as DesktopEngineStartOutcome.Failed).message)
        assertEquals(listOf(false), routes.commands.toList())
        assertEquals(setOf(karing), routes.snapshot())
        assertNull(state.policyRuntime.currentPolicySession)
    }

    @ParameterizedTest(name = "gfVPN {0}: failed preparation leaves Karing stopped and permits another retry")
    @ValueSource(booleans = [false, true])
    fun `real gfVPN handover leaves the released owner stopped after preparation fails`(automatic: Boolean) {
        val (state, routes) = configure("GFVPN", AfterDisconnect.RELEASED)
        val prompt = DesktopRouteConflictPrompt(
            "GFVPN", karing.interfaceName, "karing", DesktopVpnHandoverManager.KARING, karing, 1,
            remainingAutoPriority = listOf("GFVPN").takeIf { automatic },
        )
        repeat(2) { index ->
            if (index > 0) routes.userStartsKaring()
            val result = state.retryDesktopHandover(prompt).get(5, TimeUnit.SECONDS)
            assertTrue(result is DesktopEngineStartOutcome.Failed, "$automatic attempt $index: $result")
            assertTrue((result as DesktopEngineStartOutcome.Failed).cleanupComplete)
            awaitUi { !autoConnectPending && gfVpnStartOwner == null }
            assertEquals(List(index + 1) { false }, routes.commands.toList())
            assertEquals(emptySet<DesktopVpnRouteOwner>(), routes.snapshot())
            assertNull(state.policyRuntime.currentPolicySession)
            assertFalse(state.proxyConnectionSnapshot.operationPending)
        }
    }

    @ParameterizedTest(name = "{0}: cancelled Auto handover leaves Karing stopped before retry")
    @ValueSource(strings = ["GFVPN", "OPERA", "MASQUE"])
    fun `automatic retry cancels after Karing release without starting a transport`(engine: String) {
        val (state, routes) = configure(engine, AfterDisconnect.CANCELLED)
        val prompt = DesktopRouteConflictPrompt(
            engine, karing.interfaceName, "karing", DesktopVpnHandoverManager.KARING, karing, 1,
            remainingAutoPriority = listOf(engine),
        )
        repeat(2) { index ->
            if (index > 0) routes.userStartsKaring()
            assertEquals(
                DesktopEngineStartOutcome.Cancelled,
                state.retryDesktopHandover(prompt).get(5, TimeUnit.SECONDS),
            )
            awaitUi { !autoConnectPending && gfVpnStartOwner == null }
            assertEquals(List(index + 1) { false }, routes.commands.toList())
            assertEquals(emptySet<DesktopVpnRouteOwner>(), routes.snapshot())
            assertNull(state.policyRuntime.currentPolicySession)
        }
    }

    @ParameterizedTest(name = "{0}: fixture owner remains or changes, no engine start")
    @ValueSource(
        strings = ["WARP", "FPTN", "URNETWORK", "SINGBOX", "BYEDPI", "OPERA", "MASQUE-H2", "MASQUE-H3", "GFVPN"],
    )
    fun `fixture route must disappear before engine startup`(engine: String) {
        val (state, routes) = configure(engine, AfterDisconnect.RETAINED)
        val result = state.startDesktopEngineAttempt(engine.substringBefore('-'), true).get(5, TimeUnit.SECONDS)
        assertTrue(result is DesktopEngineStartOutcome.Failed, "$engine: $result")
        assertEquals(KARING_DISCONNECT_TIMEOUT_MESSAGE, (result as DesktopEngineStartOutcome.Failed).message)
        assertEquals(listOf(false), routes.commands.toList())
        assertEquals(setOf(karing), routes.snapshot())
        assertNull(state.policyRuntime.currentPolicySession)
        assertFalse(state.warpConnection.snapshot().sessionPresent)
        assertFalse(state.fptnConnection.snapshot().operationPending)
    }

    @ParameterizedTest(name = "{0}: fixture replacement owner is not disconnected or overwritten")
    @ValueSource(
        strings = ["WARP", "FPTN", "URNETWORK", "SINGBOX", "BYEDPI", "OPERA", "MASQUE-H2", "MASQUE-H3", "GFVPN"],
    )
    fun `fixture replacement owner prevents startup and restoration`(engine: String) {
        val (state, routes) = configure(engine, AfterDisconnect.REPLACED)
        val result = state.startDesktopEngineAttempt(engine.substringBefore('-'), true).get(5, TimeUnit.SECONDS)
        assertTrue(result is DesktopEngineStartOutcome.Failed, "$engine: $result")
        assertEquals(KARING_DISCONNECT_TIMEOUT_MESSAGE, (result as DesktopEngineStartOutcome.Failed).message)
        assertEquals(listOf(false), routes.commands.toList())
        assertEquals(setOf(replacement), routes.snapshot())
        assertNull(state.policyRuntime.currentPolicySession)
        assertFalse(state.warpConnection.snapshot().sessionPresent)
        assertFalse(state.fptnConnection.snapshot().operationPending)
    }

    @ParameterizedTest(name = "{0}: fixture cancellation leaves prior owner stopped without starting engine")
    @ValueSource(
        strings = ["WARP", "FPTN", "URNETWORK", "SINGBOX", "BYEDPI", "OPERA", "MASQUE-H2", "MASQUE-H3", "GFVPN"],
    )
    fun `fixture cancellation leaves released owner stopped`(engine: String) {
        val (state, routes) = configure(engine, AfterDisconnect.CANCELLED)
        assertEquals(
            DesktopEngineStartOutcome.Cancelled,
            state.startDesktopEngineAttempt(engine.substringBefore('-'), true).get(5, TimeUnit.SECONDS),
        )
        assertEquals(listOf(false), routes.commands.toList())
        assertEquals(emptySet<DesktopVpnRouteOwner>(), routes.snapshot())
        assertNull(state.policyRuntime.currentPolicySession)
        assertFalse(state.warpConnection.snapshot().sessionPresent)
        assertFalse(state.fptnConnection.snapshot().operationPending)
    }
}
