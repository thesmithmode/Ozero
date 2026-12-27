package ru.ozero.desktop.engines.singbox

import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.DesktopAutoContinuation
import ru.ozero.desktop.DesktopAutoHistory
import ru.ozero.desktop.DesktopAutoPass
import ru.ozero.desktop.DesktopAutoRecovery
import ru.ozero.desktop.DesktopEngineSwitch
import ru.ozero.desktop.DesktopIpInfo
import ru.ozero.desktop.DesktopVpnRouteOwner
import ru.ozero.desktop.claimAutoLoss
import ru.ozero.desktop.scheduleAutoLoss
import ru.ozero.desktop.desktopPolicyTestStore
import ru.ozero.desktop.withRecoveryCleanup
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopProxyConnection.StartOutcome
import ru.ozero.desktop.vpn.core.DesktopVpnController.State
import ru.ozero.desktop.vpn.core.LinuxPolicyProbeResult

class DesktopPolicyAutoTransferTest {
    @TempDir
    lateinit var directory: Path
    private val events = mutableListOf<String>()
    private val exit = CompletableFuture<Int>()
    private val proof = LinuxPolicyProbeResult.Verified(DesktopIpInfo("192.0.2.1", null, null, null))
    private var gateAvailable = true
    private var releaseFails = false
    private var transferFails = false
    private val guard = object : DesktopAutoGuard {
        override fun requireActive() = check(gateAvailable)

        override fun beforeTransfer() {
            events += "transfer"
            check(!transferFails)
        }

        override fun close() {
            check(!releaseFails)
            gateAvailable = false
            events += "release"
        }

        override fun runner(): SingboxPolicyTunRunner {
            requireActive()
            return desktopPolicyRuntimeFakeRunner(directory, events)
        }
    }

    private fun protectedStart(previous: DesktopPolicyRuntime.PolicySession? = null) =
        ProtectedAutoStart(previous) {
            events += "acquire"
            guard
        }

    private fun runtime() = DesktopPolicyRuntime(desktopPolicyTestStore(directory.resolve("policy.json")))

    private fun DesktopPolicyRuntime.startFirst(failClose: Boolean = false): DesktopPolicyRuntime.PolicySession {
        val target = DesktopPolicyRuntimeTestTarget("singbox", 24001, events, failClose)
        val watched = object : PolicyTunTarget by target {
            override fun exitSignal() = exit
            override fun isExited() = exit.isDone
        }
        assertEquals(
            StartOutcome.Started,
            startTargets(listOf(watched), false, autoStart = protectedStart()).get(5, TimeUnit.SECONDS),
        )
        return checkNotNull(currentPolicySession)
    }

    private fun DesktopPolicyRuntime.next(previous: DesktopPolicyRuntime.PolicySession) =
        startTargets(
            listOf(DesktopPolicyRuntimeTestTarget("masque", 24002, events)),
            false,
            autoStart = protectedStart(previous),
        ).get(5, TimeUnit.SECONDS)

    @Test
    fun `routing failure after confirmed loss cleans old routes and keeps guard`() = runBlocking {
        runtime().use { runtime ->
            val session = runtime.startFirst()
            assertTrue(runtime.markVerified(session, proof))
            exit.complete(1)
            val pass = DesktopAutoPass(listOf("SINGBOX", "BYEDPI"))
            val previous = DesktopAutoContinuation(
                DesktopEngineSwitch.Cancellation("SINGBOX"), session, pass,
                DesktopAutoHistory().selection(listOf("net"), pass.order),
            )
            val recovery = DesktopAutoRecovery(previous, "BYEDPI", AutoPolicyLoss.TARGET_EXIT)
            val switch = DesktopEngineSwitch()
            val owner = checkNotNull(switch.registerCancellation("BYEDPI"))
            val result = recovery.rejectRoutingFailure(
                runtime, switch, owner, null, "invalid ByeDPI configuration",
                current = { true }, eligible = { true }, routes = { emptySet() },
            )
            assertEquals(DesktopEngineStartOutcome.Failed(false, "invalid ByeDPI configuration"), result)
            assertNull(runtime.currentPolicySession)
            assertTrue("target:singbox" in events && "routes:close" in events)
            assertFalse("release" in events)
            assertEquals(1, events.count { it == "acquire" })
            assertEquals(State.FAILED, runtime.snapshot().state)
        }
    }

    @Test
    fun `routing failure leaves session untouched for foreign routes or stale selection`() = runBlocking {
        runtime().use { runtime ->
            val session = runtime.startFirst()
            assertTrue(runtime.markVerified(session, proof))
            exit.complete(1)
            val pass = DesktopAutoPass(listOf("SINGBOX", "BYEDPI"))
            val previous = DesktopAutoContinuation(
                DesktopEngineSwitch.Cancellation("SINGBOX"), session, pass,
                DesktopAutoHistory().selection(listOf("net"), pass.order),
            )
            val recovery = DesktopAutoRecovery(previous, "BYEDPI", AutoPolicyLoss.TARGET_EXIT)
            val routeCases = listOf(null, setOf(DesktopVpnRouteOwner("tun9", "VPN")), emptySet())
            for ((index, routes) in routeCases.withIndex()) {
                val switch = DesktopEngineSwitch()
                val owner = checkNotNull(switch.registerCancellation("BYEDPI"))
                val result = recovery.rejectRoutingFailure(
                    runtime, switch, owner, null, "invalid ByeDPI configuration",
                    current = { index != 2 }, eligible = { true }, routes = { routes },
                )
                assertTrue(result is DesktopEngineStartOutcome.Failed && !result.cleanupComplete)
                assertTrue(runtime.currentPolicySession === session)
                assertFalse("routes:close" in events || "release" in events)
            }
        }
    }

    @Test
    fun `routing failure from old recovery cannot stop a newer policy session`() = runBlocking {
        runtime().use { runtime ->
            val session = runtime.startFirst()
            assertTrue(runtime.markVerified(session, proof))
            exit.complete(1)
            val pass = DesktopAutoPass(listOf("SINGBOX", "BYEDPI"))
            val previous = DesktopAutoContinuation(
                DesktopEngineSwitch.Cancellation("SINGBOX"), session, pass,
                DesktopAutoHistory().selection(listOf("net"), pass.order),
            )
            val recovery = DesktopAutoRecovery(previous, "BYEDPI", AutoPolicyLoss.TARGET_EXIT)
            assertTrue(runtime.disconnectForAutoLoss(session).get(5, TimeUnit.SECONDS))
            assertEquals(StartOutcome.Started, runtime.next(session))
            val newer = checkNotNull(runtime.currentPolicySession)
            val closesBefore = events.count { it == "routes:close" }
            val switch = DesktopEngineSwitch()
            val owner = checkNotNull(switch.registerCancellation("BYEDPI"))
            val result = recovery.rejectRoutingFailure(
                runtime, switch, owner, null, "invalid ByeDPI configuration",
                current = { true }, eligible = { true }, routes = { emptySet() },
            )
            assertTrue(result is DesktopEngineStartOutcome.Failed && !result.cleanupComplete)
            assertTrue(runtime.currentPolicySession === newer)
            assertEquals(closesBefore, events.count { it == "routes:close" })
            assertFalse("release" in events)
        }
    }

    @Test
    fun `local proxy cannot reserve a helper lease before the startup gate`() {
        runtime().use { runtime ->
            val outcome = runtime.startTargets(
                emptyList(), false,
                targetFactories = listOf(
                    PolicyTunTargetFactory("singbox") {
                        events += "bootstrap"
                        DesktopPolicyRuntimeTestTarget("singbox", 24002, events)
                    },
                ),
                autoStart = protectedStart(),
            ).get(5, TimeUnit.SECONDS)
            assertEquals(StartOutcome.Started, outcome)
            assertEquals(listOf("acquire", "bootstrap"), events.take(2))
        }
    }

    @Test
    fun `first remote proxy bootstraps before the gate but the policy tunnel starts inside it`() {
        runtime().use { runtime ->
            val outcome = runtime.startTargets(
                emptyList(), false,
                targetFactories = listOf(
                    PolicyTunTargetFactory("masque") {
                        events += "bootstrap"
                        DesktopPolicyRuntimeTestTarget("masque", 24002, events)
                    },
                ),
                autoStart = protectedStart(),
            ).get(5, TimeUnit.SECONDS)
            assertEquals(StartOutcome.Started, outcome)
            assertEquals(listOf("bootstrap", "acquire", "device:create"), events.take(3))
        }
    }

    @Test
    fun `confirmed target exit transfers one packet gate only after old owner cleanup`() {
        runtime().use { runtime ->
            val session = runtime.startFirst()
            assertTrue(runtime.markVerified(session, proof))
            assertNull(runtime.confirmedAutoLoss(session))
            assertFalse(runtime.disconnectForAutoLoss(session).get(5, TimeUnit.SECONDS))
            exit.complete(1)
            assertEquals(AutoPolicyLoss.TARGET_EXIT, runtime.confirmedAutoLoss(session))
            assertTrue(runtime.disconnectForAutoLoss(session).get(5, TimeUnit.SECONDS))
            assertFalse(runtime.disconnectForAutoLoss(session).get(5, TimeUnit.SECONDS))
            assertEquals(State.FAILED, runtime.snapshot().state)
            assertTrue("target:singbox" in events && "routes:close" in events && "release" !in events)
            assertTrue(events.indexOf("transfer") < events.indexOf("routes:close"))
            assertEquals(StartOutcome.Started, runtime.next(session))
            assertEquals(1, events.count { it == "acquire" })
            assertTrue(events.indexOf("target:singbox") < events.lastIndexOf("routes:activate"))
            assertFalse(runtime.disconnectForAutoLoss(session).get(5, TimeUnit.SECONDS))
            assertTrue(runtime.disconnect().get(5, TimeUnit.SECONDS))
            assertEquals("release", events.last())
        }
    }

    @Test
    fun `failed guard transfer keeps the old owner and rejects the successor until stop`() {
        runtime().use { runtime ->
            val session = runtime.startFirst()
            assertTrue(runtime.markVerified(session, proof))
            exit.complete(1)
            transferFails = true
            assertFalse(runtime.disconnectForAutoLoss(session).get(5, TimeUnit.SECONDS))
            assertTrue("routes:close" !in events && "release" !in events)
            assertEquals(StartOutcome.Rejected, runtime.next(session))
            assertTrue(runtime.disconnect().get(5, TimeUnit.SECONDS))
            assertEquals("release", events.last())
        }
    }

    @Test
    fun `cleanup failure retains protection and rejects the successor until explicit stop`() {
        runtime().use { runtime ->
            val session = runtime.startFirst(failClose = true)
            assertTrue(runtime.markVerified(session, proof))
            exit.complete(1)
            assertFalse(runtime.disconnectForAutoLoss(session).get(5, TimeUnit.SECONDS))
            assertEquals(StartOutcome.Rejected, runtime.next(session))
            assertTrue("release" !in events)
            assertTrue(runtime.disconnect().get(5, TimeUnit.SECONDS))
            assertEquals("release", events.last())
            assertEquals(StartOutcome.Rejected, runtime.next(session))
        }
    }

    @Test
    fun `failure before successor allocation cannot report cleanup while the packet gate is retained`() {
        runtime().use { runtime ->
            val session = runtime.startFirst()
            assertTrue(runtime.markVerified(session, proof))
            exit.complete(1)
            assertTrue(runtime.disconnectForAutoLoss(session).get(5, TimeUnit.SECONDS))
            val error = DesktopEngineStartOutcome.Failed(true, "no target")
            assertEquals(error.copy(cleanupComplete = false), error.withRecoveryCleanup(runtime))
            assertTrue(runtime.disconnect().get(5, TimeUnit.SECONDS))
            assertEquals(error, error.withRecoveryCleanup(runtime))
        }
    }

    @Test
    fun `explicit stop in the handoff gap invalidates the successor without reacquiring a gate`() {
        runtime().use { runtime ->
            val session = runtime.startFirst()
            assertTrue(runtime.markVerified(session, proof))
            exit.complete(1)
            assertTrue(runtime.disconnectForAutoLoss(session).get(5, TimeUnit.SECONDS))
            assertTrue(runtime.disconnect().get(5, TimeUnit.SECONDS))
            assertEquals(StartOutcome.Rejected, runtime.next(session))
            assertEquals(1, events.count { it == "acquire" })
            assertEquals(1, events.count { it == "release" })
        }
    }

    @Test
    fun `only exhausted network failure after verification can claim a protected retry`() {
        runtime().use { runtime ->
            val session = runtime.startFirst()
            assertTrue(runtime.markVerified(session, proof))
            runtime.networkChanged()
            val failed = LinuxPolicyProbeResult.Failed("offline", LinuxPolicyProbeResult.Reason.NETWORK)
            val base = PolicyTime.now()
            for ((index, seconds) in listOf(0L, 2L, 7L).withIndex()) {
                val now = PolicyTime(base.nano + TimeUnit.SECONDS.toNanos(seconds), base.wallMillis + seconds * 1000)
                val job = Job()
                assertTrue(runtime.recheck(session, job, now = now))
                runtime.completeRecheck(session, job, failed, now)
                job.complete()
                if (index < 2) assertNull(runtime.confirmedAutoLoss(session))
            }
            assertEquals(AutoPolicyLoss.EGRESS_UNREACHABLE, runtime.confirmedAutoLoss(session))
            val networkEvidence = session.evidence
            session.evidence = DesktopPolicyRuntime.PolicySession.Evidence(
                4, LinuxPolicyProbeResult.Failed("route", LinuxPolicyProbeResult.Reason.ROUTE),
            )
            assertNull(runtime.confirmedAutoLoss(session))
            assertFalse(runtime.disconnectForAutoLoss(session).get(5, TimeUnit.SECONDS))
            session.evidence = networkEvidence
            assertTrue(runtime.disconnectForAutoLoss(session).get(5, TimeUnit.SECONDS))
            assertEquals(StartOutcome.Started, runtime.next(session))
            assertEquals(1, events.count { it == "acquire" })
            assertFalse("release" in events)
        }
    }

    @Test
    fun `loss before verified success and unavailable probes never trigger an automatic transition`() {
        runtime().use { runtime ->
            val session = runtime.startFirst()
            val unavailable = LinuxPolicyProbeResult.Unavailable("no evidence")
            assertTrue(runtime.markVerified(session, unavailable))
            assertFalse(runtime.ownsVerifiedEvidence(session, "singbox", unavailable))
            exit.complete(1)
            assertNull(runtime.confirmedAutoLoss(session))
            assertFalse(runtime.disconnectForAutoLoss(session).get(5, TimeUnit.SECONDS))
            assertTrue("release" !in events)
        }
    }

    @Test
    fun `one monitor can claim a loss only once and a stale choice cannot claim it`() {
        runtime().use { runtime ->
            val session = runtime.startFirst()
            val pass = DesktopAutoPass(listOf("WARP", "SINGBOX", "BYEDPI"))
            val history = DesktopAutoHistory()
            val previous = DesktopAutoContinuation(
                DesktopEngineSwitch.Cancellation("SINGBOX"), session, pass,
                history.selection(listOf("net"), pass.order),
            )
            val monitor = AtomicReference<DesktopAutoContinuation?>(previous)
            assertTrue(runtime.markVerified(session, proof))
            assertNull(monitor.claimAutoLoss(runtime))
            exit.complete(1)
            assertEquals(previous to AutoPolicyLoss.TARGET_EXIT, monitor.claimAutoLoss(runtime))
            assertNull(monitor.claimAutoLoss(runtime))
            monitor.set(previous)
            history.selectionChanged()
            assertNull(monitor.claimAutoLoss(runtime))
            assertNull(monitor.get())
            assertTrue("release" !in events)
        }
    }

    @Test
    fun `unknown or different network preserves loss until the confirmed network returns`() {
        runtime().use { runtime ->
            val session = runtime.startFirst()
            val pass = DesktopAutoPass(listOf("SINGBOX", "BYEDPI"))
            val history = DesktopAutoHistory()
            val previous = DesktopAutoContinuation(
                DesktopEngineSwitch.Cancellation("SINGBOX"), session, pass,
                history.selection(listOf("net"), pass.order),
            )
            val monitor = AtomicReference<DesktopAutoContinuation?>(previous)
            val queued = mutableListOf<() -> Unit>()
            val background = mutableListOf<() -> Unit>()
            val started = mutableListOf<DesktopAutoRecovery>()
            var network: List<String>? = null
            fun schedule() = monitor.scheduleAutoLoss(
                runtime, next = { if (it.history.matchesKnownNetwork(network)) "BYEDPI" else null },
                dispatch = { queued += it }, background = { background += it },
                current = { true }, start = { started += it },
            )
            assertTrue(runtime.markVerified(session, proof))
            exit.complete(1)
            schedule()
            network = listOf("other")
            schedule()
            assertTrue(queued.isEmpty())
            assertEquals(previous, monitor.get())
            network = listOf("net")
            schedule()
            queued.removeAt(0)()
            network = null
            background.removeAt(0)()
            assertTrue(queued.isEmpty())
            assertEquals(previous, monitor.get())
            network = listOf("net")
            schedule()
            queued.removeAt(0)()
            background.removeAt(0)()
            queued.removeAt(0)()
            assertEquals(listOf("BYEDPI"), started.map { it.next })
            assertNull(monitor.get())
            assertTrue("release" !in events)
        }
    }

    @Test
    fun `queued recovery retains loss when admission changes and never claims a replacement`() {
        runtime().use { runtime ->
            val session = runtime.startFirst()
            val pass = DesktopAutoPass(listOf("SINGBOX", "BYEDPI"))
            val history = DesktopAutoHistory()
            val previous = DesktopAutoContinuation(
                DesktopEngineSwitch.Cancellation("SINGBOX"), session, pass,
                history.selection(listOf("net"), pass.order),
            )
            val monitor = AtomicReference<DesktopAutoContinuation?>(previous)
            val queued = mutableListOf<() -> Unit>()
            val background = mutableListOf<() -> Unit>()
            val started = mutableListOf<DesktopAutoRecovery>()
            var admitted = true
            fun schedule() = monitor.scheduleAutoLoss(
                runtime, next = { "BYEDPI" }, dispatch = { queued += it },
                background = { background += it }, current = { admitted }, start = { started += it },
            )
            assertTrue(runtime.markVerified(session, proof))
            exit.complete(1)
            schedule()
            admitted = false
            queued.removeAt(0)()
            assertEquals(previous, monitor.get())
            admitted = true
            schedule()
            val replacement = DesktopAutoContinuation(previous.owner, session, pass, previous.history)
            monitor.set(replacement)
            queued.removeAt(0)()
            assertEquals(replacement, monitor.get())
            assertTrue(started.isEmpty())
            schedule()
            schedule()
            queued.removeAt(0)()
            queued.removeAt(0)()
            background.removeAt(0)()
            background.removeAt(0)()
            queued.removeAt(0)()
            queued.removeAt(0)()
            assertEquals(1, started.size)
            assertTrue("release" !in events)
        }
    }

    @Test
    fun `switch refuses foreign or unknown VPN stale selection and cancellation before touching old session`() {
        runtime().use { runtime ->
            val session = runtime.startFirst()
            assertTrue(runtime.markVerified(session, proof))
            exit.complete(1)
            val pass = DesktopAutoPass(listOf("SINGBOX", "BYEDPI"))
            val previous = DesktopAutoContinuation(
                DesktopEngineSwitch.Cancellation("SINGBOX"), session, pass,
                DesktopAutoHistory().selection(listOf("net"), pass.order),
            )
            val recovery = DesktopAutoRecovery(previous, "BYEDPI", AutoPolicyLoss.TARGET_EXIT)
            fun attempt(
                routes: Set<DesktopVpnRouteOwner>?,
                stale: Boolean = false,
                cancel: Boolean = false,
            ): DesktopEngineStartOutcome = runBlocking {
                val switch = DesktopEngineSwitch()
                val owner = checkNotNull(switch.registerCancellation("BYEDPI"))
                val cleanup = recovery.cleanupSession(
                    runtime, owner, current = { !stale }, eligible = { true },
                    routes = {
                        if (cancel) switch.cancelDuringCleanup()
                        routes
                    },
                )
                switch.connect("BYEDPI", listOf(cleanup), owner, allowReplacement = false) {
                    events += "successor"
                    DesktopEngineStartOutcome.Started
                }
            }
            assertTrue(attempt(null) is DesktopEngineStartOutcome.Failed)
            assertTrue(attempt(setOf(DesktopVpnRouteOwner("tun9", "VPN"))) is DesktopEngineStartOutcome.Failed)
            assertTrue(attempt(emptySet(), stale = true) is DesktopEngineStartOutcome.Failed)
            assertEquals(DesktopEngineStartOutcome.Cancelled, attempt(emptySet(), cancel = true))
            assertTrue(runtime.currentPolicySession === session)
            assertTrue("routes:close" !in events && "successor" !in events)
            assertEquals(DesktopEngineStartOutcome.Started, attempt(emptySet()))
            assertTrue(events.indexOf("routes:close") in 0 until events.indexOf("successor"))
            assertTrue("release" !in events)
        }
    }

    @Test
    fun `failure to observe the exit is not positive evidence of a crash`() {
        runtime().use { runtime ->
            val session = runtime.startFirst()
            assertTrue(runtime.markVerified(session, proof))
            exit.completeExceptionally(IllegalStateException("unknown"))
            assertNull(runtime.confirmedAutoLoss(session))
            assertFalse(runtime.disconnectForAutoLoss(session).get(5, TimeUnit.SECONDS))
        }
    }

    @Test
    fun `failed guard confirmation at cleanup bars successor and release can be retried`() {
        runtime().use { runtime ->
            val session = runtime.startFirst()
            assertTrue(runtime.markVerified(session, proof))
            exit.complete(1)
            gateAvailable = false
            assertFalse(runtime.disconnectForAutoLoss(session).get(5, TimeUnit.SECONDS))
            assertEquals(StartOutcome.Rejected, runtime.next(session))
            releaseFails = true
            assertFalse(runtime.disconnect().get(5, TimeUnit.SECONDS))
            assertEquals(State.FAILED, runtime.snapshot().state)
            releaseFails = false
            assertTrue(runtime.disconnect().get(5, TimeUnit.SECONDS))
            assertEquals("release", events.last())
        }
    }

    @Test
    fun `lost guard after cleanup prevents starting the next target and consumes the handoff`() {
        runtime().use { runtime ->
            val session = runtime.startFirst()
            assertTrue(runtime.markVerified(session, proof))
            exit.complete(1)
            assertTrue(runtime.disconnectForAutoLoss(session).get(5, TimeUnit.SECONDS))
            gateAvailable = false
            val failed = runtime.startTargets(
                emptyList(), false,
                targetFactories = listOf(
                    PolicyTunTargetFactory("masque") {
                        events += "successor"
                        DesktopPolicyRuntimeTestTarget("masque", 24002, events)
                    },
                ),
                autoStart = protectedStart(session),
            ).get(5, TimeUnit.SECONDS)
            assertTrue(failed is StartOutcome.Failed && !failed.cleanupComplete)
            assertTrue("successor" !in events && "release" !in events)
            assertEquals(1, events.count { it == "acquire" })
            assertEquals(StartOutcome.Rejected, runtime.next(session))
            assertTrue(runtime.disconnect().get(5, TimeUnit.SECONDS))
        }
    }
}
