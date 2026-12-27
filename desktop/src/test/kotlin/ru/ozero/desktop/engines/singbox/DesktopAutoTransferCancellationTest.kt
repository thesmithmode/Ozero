package ru.ozero.desktop.engines.singbox

import java.nio.file.Path
import java.util.Collections
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.DesktopAutoContinuation
import ru.ozero.desktop.DesktopAutoHistory
import ru.ozero.desktop.DesktopAutoPass
import ru.ozero.desktop.DesktopAutoRecovery
import ru.ozero.desktop.DesktopEngineSwitch
import ru.ozero.desktop.DesktopIpInfo
import ru.ozero.desktop.desktopPolicyTestStore
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopProxyConnection.StartOutcome
import ru.ozero.desktop.vpn.core.DesktopVpnController.State
import ru.ozero.desktop.vpn.core.LinuxPolicyProbeResult

class DesktopAutoTransferCancellationTest {
    @TempDir lateinit var directory: Path

    @Test
    fun `cancelling routing failure cleanup during transfer keeps guard`() = runBlocking {
        val events = Collections.synchronizedList(mutableListOf<String>())
        val entered = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        val exit = CompletableFuture<Int>()
        val guard = object : DesktopAutoGuard {
            override fun requireActive() = Unit
            override fun beforeTransfer() {
                entered.countDown()
                check(proceed.await(5, TimeUnit.SECONDS))
            }
            override fun close() {
                events += "release"
            }
            override fun runner() = desktopPolicyRuntimeFakeRunner(directory, events)
        }
        val target = DesktopPolicyRuntimeTestTarget("singbox", 24001, events)
        val watched = object : PolicyTunTarget by target {
            override fun exitSignal() = exit
            override fun isExited() = exit.isDone
        }
        DesktopPolicyRuntime(desktopPolicyTestStore(directory.resolve("policy.json"))).use { runtime ->
            assertEquals(
                StartOutcome.Started,
                runtime.startTargets(
                    listOf(watched), false, autoStart = ProtectedAutoStart { guard },
                ).get(5, TimeUnit.SECONDS),
            )
            val session = checkNotNull(runtime.currentPolicySession)
            assertTrue(
                runtime.markVerified(
                    session,
                    LinuxPolicyProbeResult.Verified(DesktopIpInfo("192.0.2.1", null, null, null)),
                ),
            )
            exit.complete(1)
            val pass = DesktopAutoPass(listOf("SINGBOX", "BYEDPI"))
            val previous = DesktopAutoContinuation(
                DesktopEngineSwitch.Cancellation("SINGBOX"), session, pass,
                DesktopAutoHistory().selection(listOf("net"), pass.order),
            )
            val recovery = DesktopAutoRecovery(previous, "BYEDPI", AutoPolicyLoss.TARGET_EXIT)
            val switch = DesktopEngineSwitch()
            val owner = checkNotNull(switch.registerCancellation("BYEDPI"))
            val result = async(kotlinx.coroutines.Dispatchers.Default) {
                recovery.rejectRoutingFailure(
                    runtime, switch, owner, null, "invalid ByeDPI configuration",
                    current = { true }, eligible = { true }, routes = { emptySet() },
                )
            }
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                assertTrue(switch.cancelDuringCleanup())
            } finally {
                proceed.countDown()
            }
            assertEquals(DesktopEngineStartOutcome.Cancelled, result.await())
            assertTrue("routes:close" in events)
            assertFalse("release" in events)
        }
    }

    @Test
    fun `cancellation during transfer releases protection after the old routes close`() = runBlocking {
        val events = Collections.synchronizedList(mutableListOf<String>())
        val entered = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        val exit = CompletableFuture<Int>()
        val guard = object : DesktopAutoGuard {
            override fun requireActive() = Unit
            override fun beforeTransfer() {
                events += "transfer"
                entered.countDown()
                check(proceed.await(5, TimeUnit.SECONDS))
            }
            override fun close() {
                events += "release"
            }
            override fun runner() = desktopPolicyRuntimeFakeRunner(directory, events)
        }
        val target = DesktopPolicyRuntimeTestTarget("singbox", 24001, events)
        val watched = object : PolicyTunTarget by target {
            override fun exitSignal() = exit
            override fun isExited() = exit.isDone
        }
        DesktopPolicyRuntime(desktopPolicyTestStore(directory.resolve("policy.json"))).use { runtime ->
            assertEquals(
                StartOutcome.Started,
                runtime.startTargets(
                    listOf(watched), false, autoStart = ProtectedAutoStart { guard },
                ).get(5, TimeUnit.SECONDS),
            )
            val session = checkNotNull(runtime.currentPolicySession)
            assertTrue(
                runtime.markVerified(
                    session,
                    LinuxPolicyProbeResult.Verified(DesktopIpInfo("192.0.2.1", null, null, null)),
                ),
            )
            exit.complete(1)
            val pass = DesktopAutoPass(listOf("SINGBOX", "BYEDPI"))
            val previous = DesktopAutoContinuation(
                DesktopEngineSwitch.Cancellation("SINGBOX"), session, pass,
                DesktopAutoHistory().selection(listOf("net"), pass.order),
            )
            val recovery = DesktopAutoRecovery(previous, "BYEDPI", AutoPolicyLoss.TARGET_EXIT)
            val switch = DesktopEngineSwitch()
            val owner = checkNotNull(switch.registerCancellation("BYEDPI"))
            val cleanup = recovery.cleanupSession(runtime, owner, { true }, { true }, { emptySet() })
            val result = async(kotlinx.coroutines.Dispatchers.Default) {
                switch.connect("BYEDPI", listOf(cleanup), owner, allowReplacement = false) {
                    events += "successor"
                    DesktopEngineStartOutcome.Started
                }
            }
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                assertTrue(switch.cancelDuringCleanup())
                assertFalse("release" in events)
            } finally {
                proceed.countDown()
            }
            assertEquals(DesktopEngineStartOutcome.Cancelled, result.await())
            assertEquals(State.STOPPED, runtime.snapshot().state)
            assertTrue(events.indexOf("routes:close") in 0 until events.indexOf("release"))
            assertFalse("successor" in events)
        }
    }

    @Test
    fun `abandoned transfer cleanup cannot disconnect a newer admitted session`() {
        val events = Collections.synchronizedList(mutableListOf<String>())
        val exit = CompletableFuture<Int>()
        val guard = object : DesktopAutoGuard {
            override fun requireActive() = Unit
            override fun close() {
                events += "release"
            }
            override fun runner() = desktopPolicyRuntimeFakeRunner(directory, events)
        }
        val target = DesktopPolicyRuntimeTestTarget("singbox", 24001, events)
        val watched = object : PolicyTunTarget by target {
            override fun exitSignal() = exit
            override fun isExited() = exit.isDone
        }
        DesktopPolicyRuntime(desktopPolicyTestStore(directory.resolve("policy.json"))).use { runtime ->
            assertEquals(
                StartOutcome.Started,
                runtime.startTargets(
                    listOf(watched), false, autoStart = ProtectedAutoStart { guard },
                ).get(5, TimeUnit.SECONDS),
            )
            val previous = checkNotNull(runtime.currentPolicySession)
            assertTrue(
                runtime.markVerified(
                    previous,
                    LinuxPolicyProbeResult.Verified(DesktopIpInfo("192.0.2.1", null, null, null)),
                ),
            )
            exit.complete(1)
            assertTrue(runtime.disconnectForAutoLoss(previous).get(5, TimeUnit.SECONDS))
            assertEquals(
                StartOutcome.Started,
                runtime.startTargets(
                    listOf(DesktopPolicyRuntimeTestTarget("byedpi", 24002, events)), false,
                    autoStart = ProtectedAutoStart(previous) { guard },
                ).get(5, TimeUnit.SECONDS),
            )
            val current = checkNotNull(runtime.currentPolicySession)
            assertTrue(runtime.disconnectForAutoLoss(previous, cancelled = true).get(5, TimeUnit.SECONDS))
            assertTrue(current === runtime.currentPolicySession)
            assertFalse("release" in events)
        }
    }
}
