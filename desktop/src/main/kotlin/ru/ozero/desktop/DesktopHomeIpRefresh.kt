package ru.ozero.desktop

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime.PolicySession
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.core.LinuxPolicyProbeResult

/** Refresh only through the same route-bound verifier used to establish this session. */
internal val DesktopAppState.refreshDesktopHomeIp: () -> Unit get() = refresh@{
    val session = policyRuntime.currentPolicySession ?: return@refresh
    val probe = policyProbe ?: return@refresh
    val evidence = session.evidence
    if (policyRuntime.snapshot().state != DesktopVpnController.State.VERIFIED ||
        evidence.result !is LinuxPolicyProbeResult.Verified ||
        desktopIpMetadataLookup.get() != null
    ) {
        return@refresh
    }

    val generation = desktopIpMetadataRequestGeneration.incrementAndGet()
    lateinit var lookup: Job
    lateinit var published: DesktopIpMetadataLookup
    lookup = coroutineScope.launch(start = CoroutineStart.LAZY) {
        try {
            refreshDesktopHomeIpSession(
                session = session,
                probe = probe,
                isCurrent = {
                    desktopIpMetadataRequestGeneration.get() == generation &&
                        policyRuntime.currentPolicySession === session &&
                        session.evidence === evidence &&
                        policyRuntime.snapshot().state == DesktopVpnController.State.VERIFIED
                },
                proofGeneration = evidence.generation,
                publish = { desktopConnectionIpMetadata = it },
            )
        } finally {
            desktopIpMetadataLookup.compareAndSet(published, null)
        }
    }
    published = DesktopIpMetadataLookup(lookup, session.engineId)
    publishDesktopIpLookup(
        published,
        desktopIpMetadataLookup,
        isCurrent = {
            desktopIpMetadataRequestGeneration.get() == generation &&
                policyRuntime.currentPolicySession === session
        },
        onPublished = {
            desktopConnectionIpMetadata = DesktopConnectionIpMetadata(
                session.engineId,
                null,
                loading = true,
                session = session,
                proofGeneration = evidence.generation.takeIf { session.proof.hasReaders() },
            )
        },
    )
}

/** Discard a result when the connection changed while the route-bound probe was running. */
internal suspend fun refreshDesktopHomeIpSession(
    session: PolicySession,
    probe: DesktopPolicyProbe,
    isCurrent: () -> Boolean,
    proofGeneration: Long = session.evidence.generation,
    publish: (DesktopConnectionIpMetadata) -> Unit,
) {
    if (!isCurrent()) return
    val result = try {
        withContext(Dispatchers.IO) { probe.verify(session) }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }
    if (isCurrent()) {
        publish(
            DesktopConnectionIpMetadata(
                session.engineId,
                (result as? LinuxPolicyProbeResult.Verified)?.info,
                session = session,
                proofGeneration = proofGeneration.takeIf { session.proof.hasReaders() },
            ),
        )
    }
}
