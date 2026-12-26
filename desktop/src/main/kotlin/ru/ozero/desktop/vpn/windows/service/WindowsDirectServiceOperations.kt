package ru.ozero.desktop.vpn.windows.service

import java.util.UUID

/** The route owner supplies the synchronization and the live HEV lease check. */
internal class WindowsDirectServiceOperations(
    private val ownerLock: Any,
    private val classifiers: WindowsDirectClassifierRegistry?,
    private val flows: WindowsDirectFlowRegistry?,
    private val packets: WindowsPacketLeaseRegistry?,
    private val requireIdle: () -> Unit,
    private val authorizeRoute: (WindowsPipeCaller, WindowsNetworkBrokerProtocol.Request.StartDirect) ->
        ((Boolean) -> Boolean),
    private val requireActiveRoute: (WindowsPipeCaller, UUID) -> Unit,
) {
    fun prepare(caller: WindowsPipeCaller, id: UUID) = synchronized(ownerLock) {
        caller.requireInteractiveLocal()
        packets?.requireCompatibleOwner(caller)
        requireIdle()
        checkNotNull(classifiers) { "Windows classifier is unavailable" }.prepare(caller, id)
    }

    fun state(caller: WindowsPipeCaller, id: UUID): WindowsDirectClassifierState =
        checkNotNull(classifiers) { "Windows classifier is unavailable" }.state(caller, id)

    fun register(caller: WindowsPipeCaller, id: UUID, pid: Int) {
        checkNotNull(classifiers) { "Windows classifier is unavailable" }.register(caller, id, pid.toLong())
    }

    fun stopClassifier(caller: WindowsPipeCaller, id: UUID) = synchronized(ownerLock) {
        requireIdle()
        checkNotNull(classifiers) { "Windows classifier is unavailable" }.close(caller, id)
    }

    fun start(caller: WindowsPipeCaller, request: WindowsNetworkBrokerProtocol.Request.StartDirect) =
        synchronized(ownerLock) {
            val authorized = authorizeRoute(caller, request)
            checkNotNull(flows) { "Windows direct flow is unavailable" }.start(
                caller, request.leaseId, request.flowId, request.destination.address,
                request.destination.port, request.destination.transport, authorized,
            )
        }

    fun stop(caller: WindowsPipeCaller, leaseId: UUID, flowId: UUID) = synchronized(ownerLock) {
        requireActiveRoute(caller, leaseId)
        checkNotNull(flows) { "Windows direct flow is unavailable" }.stop(caller, leaseId, flowId)
    }
}
