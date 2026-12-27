package ru.ozero.desktop.engines.singbox

import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Job
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.DesktopIpInfo
import ru.ozero.desktop.desktopPolicyTestStore
import ru.ozero.desktop.vpn.core.DesktopProxyConnection.StartOutcome
import ru.ozero.desktop.vpn.core.LinuxPolicyProbeResult

class DesktopPolicyAutoWatchTest {
    @TempDir lateinit var directory: Path
    private val events = mutableListOf<String>()
    private val verified = LinuxPolicyProbeResult.Verified(DesktopIpInfo("192.0.2.1", null, null, null))
    private fun time(seconds: Long) = PolicyTime(TimeUnit.SECONDS.toNanos(seconds), seconds * 1000)

    @Test
    fun `live auto process with repeatedly failed upstream requires confirmation before loss`() {
        val guard = object : DesktopAutoGuard {
            override fun requireActive() = Unit
            override fun runner() = desktopPolicyRuntimeFakeRunner(directory, events)
            override fun close() = Unit
        }
        DesktopPolicyRuntime(desktopPolicyTestStore(directory.resolve("policy.json"))).use { runtime ->
            val target = DesktopPolicyRuntimeTestTarget("singbox", 24001, events)
            assertEquals(
                StartOutcome.Started,
                runtime.startTargets(
                    listOf(target), false, autoStart = ProtectedAutoStart { guard },
                ).get(5, TimeUnit.SECONDS),
            )
            val session = checkNotNull(runtime.currentPolicySession)
            val startup = Job()
            assertTrue(runtime.attachProbe(session, startup))
            assertTrue(runtime.markVerified(session, verified, time(0)))
            startup.complete()
            assertFalse(runtime.recheck(session, periodicAuto = true, now = time(59)))
            assertFalse(runtime.recheck(session, periodicAuto = false, now = time(60)))
            val failure = LinuxPolicyProbeResult.Unavailable(
                "offline", LinuxPolicyProbeResult.UnavailableKind.PROBE_ENDPOINTS_UNREACHABLE,
                LinuxPolicyProbeResult.Reason.NETWORK,
            )
            for (second in listOf(60L, 62L, 67L)) {
                val probe = Job()
                assertTrue(runtime.recheck(session, probe, periodicAuto = true, now = time(second)))
                assertFalse(runtime.recheck(session, Job(), periodicAuto = true, now = time(second)))
                runtime.completeRecheck(session, probe, failure, time(second))
                probe.complete()
                if (second < 67) assertNull(runtime.confirmedAutoLoss(session))
            }
            assertEquals(AutoPolicyLoss.EGRESS_UNREACHABLE, runtime.confirmedAutoLoss(session))
            assertFalse(events.contains("routes:close"))
        }
    }

    @Test
    fun `one failed check followed by success keeps the same session`() {
        val guard = object : DesktopAutoGuard {
            override fun requireActive() = Unit
            override fun runner() = desktopPolicyRuntimeFakeRunner(directory, events)
            override fun close() = Unit
        }
        DesktopPolicyRuntime(desktopPolicyTestStore(directory.resolve("policy.json"))).use { runtime ->
            val target = DesktopPolicyRuntimeTestTarget("singbox", 24001, events)
            assertEquals(
                StartOutcome.Started,
                runtime.startTargets(
                    listOf(target), false, autoStart = ProtectedAutoStart { guard },
                ).get(5, TimeUnit.SECONDS),
            )
            val session = checkNotNull(runtime.currentPolicySession)
            val startup = Job()
            assertTrue(runtime.attachProbe(session, startup))
            assertTrue(runtime.markVerified(session, verified, time(0)))
            startup.complete()
            val first = Job()
            assertTrue(runtime.recheck(session, first, periodicAuto = true, now = time(60)))
            runtime.completeRecheck(
                session, first,
                LinuxPolicyProbeResult.Failed("offline", LinuxPolicyProbeResult.Reason.NETWORK), time(60),
            )
            first.complete()
            assertNull(runtime.confirmedAutoLoss(session))
            val second = Job()
            assertTrue(runtime.recheck(session, second, periodicAuto = true, now = time(62)))
            runtime.completeRecheck(session, second, verified, time(62))
            second.complete()
            assertNull(runtime.confirmedAutoLoss(session))
            assertFalse(runtime.recheck(session, periodicAuto = true, now = time(121)))
            assertEquals(session, runtime.currentPolicySession)
        }
    }

    @Test
    fun `ambiguous probe results never confirm an upstream loss`() {
        val watch = PolicyAutoWatch()
        watch.verified(time(0).nano)
        watch.start(time(60).nano)
        val offline = LinuxPolicyProbeResult.Unavailable(
            "offline", LinuxPolicyProbeResult.UnavailableKind.PROBE_ENDPOINTS_UNREACHABLE,
            LinuxPolicyProbeResult.Reason.NETWORK,
        )
        val inconclusive = LinuxPolicyProbeResult.Unavailable("checker unavailable")
        watch.record(offline)
        watch.record(inconclusive)
        val last = watch.record(offline)
        assertEquals(offline, last)
        assertFalse(watch.allowsLoss())
    }
}
