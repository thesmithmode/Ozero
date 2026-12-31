package ru.ozero.desktop.engines.singbox

import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.DesktopAutoContinuation
import ru.ozero.desktop.DesktopAutoGuardRules
import ru.ozero.desktop.DesktopAutoHistory
import ru.ozero.desktop.DesktopAutoPass
import ru.ozero.desktop.DesktopAutoRecovery
import ru.ozero.desktop.DesktopConnectionOrder
import ru.ozero.desktop.DesktopEngineSessionVerifier
import ru.ozero.desktop.DesktopEngineSwitch
import ru.ozero.desktop.desktopPolicyTestStore
import ru.ozero.desktop.effectiveManualEngineId
import ru.ozero.desktop.scheduleAutoLoss
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopUserPreferences
import ru.ozero.desktop.vpn.core.DesktopAutoConnectCoordinator
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopVpnController.State
import ru.ozero.desktop.vpn.routing.RoutingConfigInspector

@Tag("native")
@EnabledOnOs(OS.LINUX, OS.WINDOWS)
class DesktopPolicyLocalLossTest {
    @TempDir
    lateinit var directory: Path
    private val events = CopyOnWriteArrayList<String>()
    private val starts = mutableListOf<String>()
    private val switch = DesktopEngineSwitch()
    private val guard = object : DesktopAutoGuard {
        override fun requireActive() = check("release" !in events)
        override fun runner() = desktopPolicyRuntimeFakeRunner(directory, events)
        override fun beforeTransfer() {
            events += "transfer"
        }
        override fun close() {
            events += "release"
        }
    }

    private fun runtime() = DesktopPolicyRuntime(
        desktopPolicyTestStore(directory.resolve("policy.json")),
        cancelPendingStarts = {},
        resetRouteEvents = {},
        runnerFactory = { desktopPolicyRuntimeFakeRunner(directory, events) },
    )

    @Test
    fun `manual reconnect keeps the saved choice after a live loss`() = exercise { runtime, traffic ->
        val preferences = DesktopPreferencesStore(directory.resolve("user.properties"))
        preferences.save(
            DesktopUserPreferences(
                manualEngineId = "SINGBOX",
                engineAutoPriority = listOf("OPERA", "SINGBOX", "WARP"),
            ),
        )
        fun reconnect(fail: Boolean = false) {
            val saved = preferences.load()
            val order = DesktopConnectionOrder.initial(saved)
            assertEquals("SINGBOX", order.manualEngineId)
            assertEquals(listOf("SINGBOX"), order.priority)
            assertFalse(order.allowFallback)
            assertEquals("OPERA", saved.engineAutoPriority.first())
            DesktopAutoConnectCoordinator().use { coordinator ->
                val result = coordinator.connect(
                    priority = order.priority,
                    eligible = { true },
                    allowFallback = order.allowFallback,
                    start = { id ->
                        starts += id
                        val outcome = if (fail) {
                            traffic.rejectInvalidStart()
                            DesktopEngineStartOutcome.Failed(true, "invalid outbound")
                        } else {
                            traffic.startAndVerify(runtime, id, null)
                            DesktopEngineStartOutcome.Started
                        }
                        CompletableFuture.completedFuture(outcome)
                    },
                ).get(30, TimeUnit.SECONDS)
                val expected = if (fail) {
                    DesktopAutoConnectCoordinator.Result.Exhausted("invalid outbound", true)
                } else {
                    DesktopAutoConnectCoordinator.Result.Connected("SINGBOX")
                }
                assertEquals(expected, result)
            }
        }
        reconnect()
        val previous = checkNotNull(runtime.currentPolicySession)
        interrupt(runtime, traffic)
        assertNull(runtime.confirmedAutoLoss(previous))
        assertFalse(runtime.disconnectForAutoLoss(previous).get(5, TimeUnit.SECONDS))
        assertEquals(listOf("SINGBOX"), starts)
        assertTrue(runtime.disconnect().get(5, TimeUnit.SECONDS))
        reconnect(fail = true)
        assertEquals(listOf("SINGBOX", "SINGBOX"), starts)
        assertNull(runtime.currentPolicySession)
        reconnect()
        assertNotSame(previous, runtime.currentPolicySession)
        assertEquals(listOf("SINGBOX", "SINGBOX", "SINGBOX"), starts)
        assertEquals("SINGBOX", preferences.load().effectiveManualEngineId())
    }

    @Test
    fun `Auto consumes real target exit once and verifies traffic on the first eligible successor`() =
        exercise { runtime, traffic ->
            val order = DesktopConnectionOrder.initial(
                DesktopUserPreferences(
                    manualEngineId = null, engineAutoPriority = listOf("FPTN", "OPERA", "WARP", "SINGBOX", "GFVPN"),
                ),
            )
            val pass = DesktopAutoPass(order.priority)
            val history = DesktopAutoHistory()
            val network = listOf("loopback")
            val selection = history.selection(network, pass.order)
            val config = desktopPolicyTestStore(directory.resolve("policy.json")).loadConfig()
            val rules = DesktopAutoGuardRules(
                policyId = { DesktopEngineSessionVerifier.policyEngineIdForAttempt(it) },
                required = { RoutingConfigInspector.requiredEngineIds(config, it) },
                standaloneByeDpi = { false },
                upstreamHosts = { traffic.upstreamHosts },
            )
            fun available(id: String) = id != "WARP"
            fun eligible(id: String) = id in selection.candidates && available(id)
            val owner = startAuto(runtime, traffic, order, pass, rules, ::eligible)
            val old = checkNotNull(runtime.currentPolicySession)
            val continuation = DesktopAutoContinuation(owner, old, pass, selection)
            val watch = AtomicReference<DesktopAutoContinuation?>(continuation)
            fun scan() = watch.scheduleAutoLoss(
                runtime,
                next = { it.nextOnCurrentNetwork(network, history, ::available, rules) },
                dispatch = { it() },
                background = { it() },
                current = { runtime.currentPolicySession === old && switch.isLatestAttempt(owner) },
                start = { recovery -> transfer(runtime, traffic, recovery, ::eligible) },
            )
            scan()
            assertEquals(listOf("FPTN", "OPERA"), starts)
            interrupt(runtime, traffic)
            assertEquals(AutoPolicyLoss.TARGET_EXIT, runtime.confirmedAutoLoss(old))
            assertNull(continuation.nextOnCurrentNetwork(listOf("changed"), history, ::available, rules))
            assertNull(continuation.nextOnCurrentNetwork(network, history, { true }, rules))
            scan()
            assertNull(watch.get())
            scan()
            assertEquals(listOf("FPTN", "OPERA", "SINGBOX"), starts)
            assertNotSame(old, runtime.currentPolicySession)
            assertEquals(1, events.count { it == "acquire" })
            assertEquals(1, events.count { it == "transfer" })
            assertTrue(events.indexOf("transfer") < events.indexOf("routes:close"))
            assertTrue(events.indexOf("routes:close") < events.lastIndexOf("routes:activate"))
            assertFalse("release" in events)
            assertTrue(runtime.disconnect().get(5, TimeUnit.SECONDS))
            assertEquals("release", events.last())
        }

    private fun startAuto(
        runtime: DesktopPolicyRuntime,
        traffic: LocalPolicyTraffic,
        order: DesktopConnectionOrder,
        pass: DesktopAutoPass,
        rules: DesktopAutoGuardRules,
        eligible: (String) -> Boolean,
    ): DesktopEngineSwitch.Cancellation {
        lateinit var owner: DesktopEngineSwitch.Cancellation
        val result = DesktopAutoConnectCoordinator().use { coordinator ->
            coordinator.connect(order.priority, eligible, order.allowFallback, start = { id ->
                starts += id
                owner = checkNotNull(switch.registerCancellation(id))
                val outcome = runBlocking {
                    switch.connect(id, emptyList(), owner) start@{
                        if (id == "FPTN") return@start DesktopEngineStartOutcome.Failed(true, "unavailable")
                        assertEquals("OPERA", id)
                        assertEquals("SINGBOX", pass.transition(id, eligible, rules::supports, rules::canBootstrap))
                        // Opera's policy slot uses a loopback sing-box transport, without contacting the provider.
                        val protection = ProtectedAutoStart(null) {
                            events += "acquire"
                            guard
                        }
                        owner.protectedAutoStart = protection
                        traffic.startAndVerify(runtime, id, protection)
                        DesktopEngineStartOutcome.Started
                    }
                }
                CompletableFuture.completedFuture(outcome)
            }).get(30, TimeUnit.SECONDS)
        }
        assertEquals(DesktopAutoConnectCoordinator.Result.Connected("OPERA"), result)
        return owner
    }

    private fun transfer(
        runtime: DesktopPolicyRuntime,
        traffic: LocalPolicyTraffic,
        recovery: DesktopAutoRecovery,
        eligible: (String) -> Boolean,
    ) {
        val order = DesktopConnectionOrder.resume(recovery)
        assertFalse(order.allowFallback)
        assertEquals(listOf("SINGBOX"), order.priority)
        val attempt = checkNotNull(switch.registerCancellation(recovery.next))
        val old = recovery.previous.session
        val cleanup = recovery.cleanupSession(
            runtime, attempt,
            current = { runtime.currentPolicySession === old },
            eligible = { eligible(recovery.next) },
            routes = { emptySet() },
        )
        val result = DesktopAutoConnectCoordinator().use { coordinator ->
            coordinator.connect(order.priority, eligible, order.allowFallback, start = { id ->
                val outcome = runBlocking {
                    switch.connect(id, listOf(cleanup), attempt, false, order.retryGuard) {
                        starts += id
                        assertEquals("SINGBOX", id)
                        val transfer = ProtectedAutoStart(old) { error("Guard reacquired") }
                        traffic.startAndVerify(runtime, id, transfer)
                        DesktopEngineStartOutcome.Started
                    }
                }
                CompletableFuture.completedFuture(outcome)
            }).get(30, TimeUnit.SECONDS)
        }
        assertEquals(DesktopAutoConnectCoordinator.Result.Connected("SINGBOX"), result)
    }

    private fun interrupt(runtime: DesktopPolicyRuntime, traffic: LocalPolicyTraffic) {
        traffic.interruptRequest()
        runBlocking {
            withTimeout(5_000) {
                while (runtime.snapshot().state != State.FAILED) delay(10)
            }
        }
    }

    private fun exercise(test: (DesktopPolicyRuntime, LocalPolicyTraffic) -> Unit) {
        BundledSingboxRuntime.extract().use { bundle ->
            LocalPolicyTraffic(bundle.executable, directory).use { traffic ->
                runtime().use { test(it, traffic) }
                traffic.assertNoDirectConnection()
            }
        }
    }
}
