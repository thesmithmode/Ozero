package ru.ozero.desktop

import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime
import ru.ozero.desktop.engines.singbox.PolicyRevisionProof
import ru.ozero.desktop.vpn.core.LinuxPolicyProbeResult
import ru.ozero.desktop.vpn.routing.DesktopRoutingAction
import ru.ozero.desktop.vpn.routing.DesktopRoutingPolicy

class DesktopHomeIpRefreshTest {
    private val session = DesktopPolicyRuntime.PolicySession(
        DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, emptyList()),
        "WARP",
        "1.1.1.1",
    )
    private val info = DesktopIpInfo("192.0.2.1", null, null, null)

    @Test
    fun `a late refresh retains its original proof generation`() = runBlocking {
        val guarded = DesktopPolicyRuntime.PolicySession(
            session.policy,
            "WARP",
            "1.1.1.1",
            PolicyRevisionProof(listOf({ "revision" }), true),
        )
        val current = LinuxPolicyProbeResult.Verified(DesktopIpInfo("192.0.2.2", null, null, null))
        guarded.evidence = DesktopPolicyRuntime.PolicySession.Evidence(1, LinuxPolicyProbeResult.Verified(info))
        var published: DesktopConnectionIpMetadata? = null
        val probe = DesktopPolicyProbe {
            guarded.evidence = DesktopPolicyRuntime.PolicySession.Evidence(2, current)
            LinuxPolicyProbeResult.Verified(info)
        }
        refreshDesktopHomeIpSession(guarded, probe, { true }) { published = it }
        assertEquals(1L, published?.proofGeneration)
        assertEquals(
            DesktopConnectionIpMetadata("WARP", current.info, session = guarded),
            desktopHomeIpMetadata(DesktopHomeAccess.Confirmed, "WARP", current, published, guarded),
        )
    }

    @Test
    fun `successful refresh publishes verified info for the captured session`() = runBlocking {
        var published: DesktopConnectionIpMetadata? = null
        refreshDesktopHomeIpSession(
            session,
            DesktopPolicyProbe { LinuxPolicyProbeResult.Verified(info) },
            { true },
        ) { published = it }
        assertEquals(DesktopConnectionIpMetadata("WARP", info, session = session), published)
    }

    @Test
    fun `session change prevents publishing and prevents starting a stale refresh`() = runBlocking {
        val current = AtomicBoolean(true)
        var published: DesktopConnectionIpMetadata? = null
        val probe = DesktopPolicyProbe {
            current.set(false)
            LinuxPolicyProbeResult.Verified(info)
        }
        refreshDesktopHomeIpSession(session, probe, current::get) { published = it }
        assertNull(published)
        var invoked = false
        val staleProbe = DesktopPolicyProbe {
            invoked = true
            LinuxPolicyProbeResult.Verified(info)
        }
        refreshDesktopHomeIpSession(session, staleProbe, current::get) { published = it }
        assertEquals(false, invoked)
        assertNull(published)
    }

    @Test
    fun `failed probes publish an error and cancellation propagates`() {
        runBlocking {
            var published: DesktopConnectionIpMetadata? = null
            refreshDesktopHomeIpSession(session, DesktopPolicyProbe { error("failed") }, { true }) { published = it }
            assertEquals(DesktopConnectionIpMetadata("WARP", null, session = session), published)
        }
        assertThrows(CancellationException::class.java) {
            runBlocking {
                refreshDesktopHomeIpSession(session, DesktopPolicyProbe { throw CancellationException() }, { true }) {
                    error("Cancelled refresh must not publish")
                }
            }
        }
    }

    @Test
    fun `unverified results replace previous metadata without reporting an IP`() = runBlocking {
        val results = listOf(
            LinuxPolicyProbeResult.Failed("verification failed"),
            LinuxPolicyProbeResult.Unavailable("verification unavailable"),
        )
        for (result in results) {
            val published = mutableListOf<DesktopConnectionIpMetadata>()
            refreshDesktopHomeIpSession(session, DesktopPolicyProbe { result }, { true }) { published += it }
            assertEquals(listOf(DesktopConnectionIpMetadata("WARP", null, session = session)), published)
        }
    }

    @Test
    fun `a failed probe after session replacement cannot replace current metadata`() = runBlocking {
        val current = AtomicBoolean(true)
        val probe = DesktopPolicyProbe {
            current.set(false)
            error("probe failed after replacement")
        }
        var published: DesktopConnectionIpMetadata? = null
        refreshDesktopHomeIpSession(session, probe, current::get) { published = it }
        assertNull(published)
    }
}
