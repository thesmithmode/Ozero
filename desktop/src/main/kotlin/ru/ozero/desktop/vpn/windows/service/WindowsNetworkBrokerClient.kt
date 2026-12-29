package ru.ozero.desktop.vpn.windows.service

import ru.ozero.desktop.vpn.routing.RouteConfigurationException
import ru.ozero.desktop.vpn.routing.RouteConfigurator
import ru.ozero.desktop.vpn.routing.RoutePlan
import ru.ozero.desktop.vpn.forwarder.HevProcessHandle
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Unprivileged UI client. It talks only to the installed service at its fixed local pipe name. */
class WindowsNetworkBrokerClient internal constructor(
    private val nativeHandoverEnabled: Boolean = false,
    private val handover: WindowsBrokerHandover = WindowsSystemBrokerHandover,
    private val pipeFactory: ((String) -> Unit) -> WindowsNetworkBrokerTransport,
) : RouteConfigurator {
    constructor() : this(true, WindowsSystemBrokerHandover, { onStage -> PipeConnection.open(onStage) })

    @Volatile private var activeLease: BrokerLease? = null

    @Volatile private var activePacket: WindowsBrokerPacketLease? = null

    @Volatile private var activeClassifier: WindowsBrokerClassifierLease? = null

    @Volatile private var classifierStarting = false

    @Volatile private var packetStarting = false

    @Volatile private var networkStarting = false

    @Volatile private var packetRetiring = false

    internal val directBroker: WindowsDirectBroker
        get() = synchronized(this) {
            val route = checkNotNull(activeLease) { "No Windows route lease is active" }
            val classifier = checkNotNull(activeClassifier) { "No Windows classifier lease is active" }
            WindowsDirectBroker(route.leaseId, classifier)
        }

    override fun activate(plan: RoutePlan): AutoCloseable {
        require(plan.fwmark == null) { "Windows network broker rejects Linux route plans" }
        if (activeLease != null) {
            val existing = synchronized(this) {
                if (networkStarting) throw RouteConfigurationException("Windows network service is already in use")
                checkNotNull(activeLease) { "The Windows service lease is no longer active" }
            }
            return existing.attachRoutes(plan)
        }
        require(plan.warpTelegramRoutes.isEmpty()) {
            "WARP route targets require an active typed WARP egress lease"
        }
        val borrowed = reserveNetworkConnection()
        return PacketStartupCleanup(this).withReservedPacketCleanup(borrowed) { consume ->
            withNativeHandover(nativeHandoverEnabled, handover, plan.consentHandover, plan.egressOnly) {
                activateRoutes(plan, borrowed, consume)
            }
        }
    }

    private fun activateRoutes(
        plan: RoutePlan,
        borrowed: WindowsBrokerPipe?,
        consume: () -> Unit,
    ): AutoCloseable {
        require(plan.fwmark == null) { "Windows network broker rejects Linux route plans" }
        require(plan.warpTelegramRoutes.isEmpty()) {
            "WARP route targets require an active typed WARP egress lease"
        }
        consume()
        val connection = borrowed ?: pipeFactory {}
        val leaseId = UUID.randomUUID()
        try {
            connection.exchange(
                WindowsNetworkBrokerProtocol.Request.Start(UUID.randomUUID(), leaseId, plan),
            )
            val ownedConnection = borrowed ?: WindowsSharedBrokerPipe(connection).acquire()
            return BrokerLease(this, ownedConnection, leaseId, reconnect = { pipeFactory {} }).also { active ->
                synchronized(this) {
                    check(activeLease == null) { "A Windows network service lease is already connected" }
                    activeLease = active
                }
            }
        } catch (failure: Throwable) {
            retireFailedPipe(connection, failure)
            throw RouteConfigurationException(
                "Windows network service could not activate the route lease", failure,
            )
        }
    }

    @Synchronized
    private fun reserveNetworkConnection(allowPacket: Boolean = true): WindowsBrokerPipe? {
        val packetBusy = packetStarting || packetRetiring
        val startupBusy = packetBusy || networkStarting || classifierStarting
        val leaseBusy = activeLease != null || (!allowPacket && (activePacket != null || activeClassifier != null))
        if (startupBusy || leaseBusy) {
            throw RouteConfigurationException("Windows network service is already in use")
        }
        networkStarting = true
        return try {
            activeClassifier?.borrow() ?: activePacket?.borrow()
        } catch (failure: Throwable) {
            networkStarting = false
            throw failure
        }
    }

    @Synchronized
    private fun finishNetworkStart() {
        networkStarting = false
    }

    private class PacketStartupCleanup(private val client: WindowsNetworkBrokerClient) {
        fun <T> run(action: () -> T): T = with(client) {
            val packet = activePacket
            try {
                action()
            } catch (failure: Throwable) {
                cleanupFailedStartup(packet, failure)
                throw failure
            }
        }

        private fun cleanupFailedStartup(packet: WindowsBrokerPacketLease?, failure: Throwable) = with(client) {
            val networkIdle = activeLease == null && !networkStarting
            val classifierIdle = activeClassifier == null
            val cleanupSafe = networkIdle && classifierIdle
            if (packet != null && activePacket === packet && cleanupSafe) {
                packet.retire()
                val pending = rollbackPacketAfterNetworkFailure(packet, failure)
                if (pending != null) {
                    throw RouteConfigurationException(
                        "Windows packet tunnel cleanup is incomplete", failure, pending,
                    )
                }
            }
        }

        fun <T> withReservedPacketCleanup(
            borrowed: WindowsBrokerPipe?,
            action: (() -> Unit) -> T,
        ): T {
            var retiring = false
            try {
                return run {
                    runReservedPacketAction(borrowed, action) { retiring = true }
                }
            } finally {
                if (retiring) synchronized(client) { client.packetRetiring = false }
            }
        }

        private fun <T> runReservedPacketAction(
            borrowed: WindowsBrokerPipe?,
            action: (() -> Unit) -> T,
            onRetiring: () -> Unit,
        ): T = with(client) {
            var consumed = false
            try {
                return@with action { consumed = true }
            } catch (failure: Throwable) {
                if (borrowed != null) {
                    synchronized(this) { packetRetiring = true }
                    onRetiring()
                    activePacket?.retire()
                }
                if (!consumed && borrowed != null) {
                    runCatching(borrowed::close).onFailure(failure::addSuppressed)
                }
                throw failure
            } finally {
                finishNetworkStart()
            }
        }
    }

    internal fun startPacketSession(
        kind: WindowsPacketTunnelKind,
        onStage: (String) -> Unit = {},
        openData: (UUID) -> WindowsPacketClientChannel = { id -> PipeConnection.openPacket(id) },
    ): WindowsBrokerPacketSession {
        synchronized(this) {
            val startsIdle = !packetStarting && !networkStarting && !classifierStarting
            val leasesIdle = activePacket == null && activeLease == null && activeClassifier == null
            check(startsIdle && leasesIdle) {
                "A Windows network service lease is already connected"
            }
            packetStarting = true
        }
        try {
            return startPacketSessionReserved(kind, onStage, openData)
        } finally {
            synchronized(this) { packetStarting = false }
        }
    }

    private fun startPacketSessionReserved(
        kind: WindowsPacketTunnelKind,
        onStage: (String) -> Unit,
        openData: (UUID) -> WindowsPacketClientChannel,
    ): WindowsBrokerPacketSession {
        fun report(stage: String) {
            runCatching { onStage(stage) }
        }
        val id = UUID.randomUUID()
        report("control-open-started")
        val shared = WindowsSharedBrokerPipe(pipeFactory {})
        report("control-open-completed")
        val lease = WindowsBrokerPacketLease(
            id, shared, shared.acquire(), reconnect = { pipeFactory {} },
            routeInUse = { activeLease != null || activeClassifier != null || networkStarting || classifierStarting },
            onClosed = { closed ->
                synchronized(this) {
                    if (activePacket === closed) activePacket = null
                }
            },
        )
        synchronized(this) { activePacket = lease }
        return lease.startDevice(kind, { openData(id) }, ::report)
    }

    internal fun prepareClassifier(
        programData: java.nio.file.Path = java.nio.file.Path.of(
            checkNotNull(System.getenv("ProgramData")) { "ProgramData is unavailable" },
        ),
    ): WindowsBrokerClassifierLease {
        val packet = synchronized(this) {
            val packetBusy = packetStarting || packetRetiring
            val busy = packetBusy || networkStarting || classifierStarting
            check(!busy && activeLease == null && activeClassifier == null) { "Windows broker is already in use" }
            classifierStarting = true
            activePacket
        }
        try {
            val acquire: () -> WindowsBrokerPipe = if (packet != null) {
                packet::borrow
            } else {
                val shared = WindowsSharedBrokerPipe(pipeFactory {})
                shared::acquire
            }
            val lease = WindowsBrokerClassifierLease(
                UUID.randomUUID(), acquire(), acquire, reconnect = { pipeFactory {} },
                routeInUse = { activeLease != null || networkStarting },
                onClosed = { closed ->
                    synchronized(this) {
                        if (activeClassifier === closed) activeClassifier = null
                    }
                },
                programData = programData,
            )
            synchronized(this) { activeClassifier = lease }
            return prepareClassifierLease(lease)
        } finally {
            synchronized(this) { classifierStarting = false }
        }
    }

    private fun prepareClassifierLease(lease: WindowsBrokerClassifierLease): WindowsBrokerClassifierLease {
        try {
            lease.prepare()
            return lease
        } catch (failure: Throwable) {
            try {
                lease.close()
            } catch (cleanupFailure: Throwable) {
                failure.addSuppressed(cleanupFailure)
                throw RouteConfigurationException("Windows classifier cleanup is incomplete", failure, lease)
            }
            throw RouteConfigurationException("Windows classifier preparation failed", failure)
        }
    }

    /** Starts WARP through the installed system service; no local process or elevation path exists here. */
    internal fun startWarpSession(
        configIni: String,
        bypassLan: Boolean,
        egressOnly: Boolean,
        onStage: (String) -> Unit = {},
    ): WindowsWarpBrokerSession = startWarpSession(configIni, bypassLan, egressOnly, false, onStage)

    internal fun startWarpSession(
        configIni: String,
        bypassLan: Boolean,
        egressOnly: Boolean,
        consentHandover: Boolean,
        onStage: (String) -> Unit = {},
    ): WindowsWarpBrokerSession {
        reserveNetworkConnection(allowPacket = false)
        var brokerStarted = false
        try {
            runCatching { onStage("native-handover-started") }
            return withNativeHandover(nativeHandoverEnabled, handover, consentHandover, egressOnly, onStage) {
                brokerStarted = true
                runCatching { onStage("native-handover-completed") }
                startWarpSessionInternal(configIni, bypassLan, egressOnly, onStage)
            }
        } catch (failure: Throwable) {
            if (!brokerStarted) runCatching { onStage("native-handover-failed") }
            throw failure
        } finally {
            finishNetworkStart()
        }
    }

    private fun startWarpSessionInternal(
        configIni: String,
        bypassLan: Boolean,
        egressOnly: Boolean,
        onStage: (String) -> Unit,
    ): WindowsWarpBrokerSession {
        val reportStage: (String) -> Unit = { stage -> runCatching { onStage(stage) } }
        reportStage("broker-pipe-open-started")
        val connection = pipeFactory { stage -> reportStage(safePipeOpenStage(stage)) }
        reportStage("broker-pipe-open-completed")
        val leaseId = UUID.randomUUID()
        try {
            reportStage("broker-start-request-started")
            val response = connection.exchange(
                WindowsNetworkBrokerProtocol.Request.StartWarp(
                    UUID.randomUUID(), leaseId, configIni, bypassLan, egressOnly,
                ),
                reportStage,
            )
            reportStage("broker-start-response-accepted")
            val interfaceName = requireNotNull(response.tunnelInterfaceName) {
                "Windows network service did not return the WARP tunnel identity"
            }
            val ownedConnection = WindowsSharedBrokerPipe(connection).acquire()
            val lease = BrokerLease(this, ownedConnection, leaseId, warpEgressOnly = egressOnly) { pipeFactory {} }
            reportStage("broker-lease-publication-started")
            synchronized(this) {
                check(activeLease == null) { "A Windows network service lease is already connected" }
                activeLease = lease
            }
            reportStage("broker-lease-published")
            return WindowsWarpBrokerSession(
                interfaceName,
                lease,
                verifyLease = { lease.verify(WindowsVerifiedLeaseKind.WARP, interfaceName) },
                checkLease = lease::checkWarpHealth,
            )
        } catch (failure: Throwable) {
            reportStage("broker-start-client-failed")
            connection.close()
            throw RouteConfigurationException("Windows network service could not start the WARP tunnel", failure)
        }
    }

    internal fun startHevSession(
        request: WindowsNetworkBrokerProtocol.Request.StartHev,
        guard: WindowsAutoGuard? = null,
    ): HevProcessHandle {
        val borrowed = reserveNetworkConnection()
        return PacketStartupCleanup(this).withReservedPacketCleanup(borrowed) { consume ->
            withNativeHandover(nativeHandoverEnabled, handover, consent = false, egressOnly = false) {
                consume()
                startHevSessionAfterNativeHandover(request, borrowed, guard)
            }
        }
    }

    private fun startHevSessionAfterNativeHandover(
        request: WindowsNetworkBrokerProtocol.Request.StartHev,
        borrowed: WindowsBrokerPipe?,
        guard: WindowsAutoGuard?,
    ): HevProcessHandle {
        val connection = borrowed ?: pipeFactory {}
        try {
            guard?.requestIssued(request.leaseId)
            connection.exchange(request)
            val ownedConnection = borrowed ?: WindowsSharedBrokerPipe(connection).acquire()
            val lease = BrokerLease(this, ownedConnection, request.leaseId, reconnect = { pipeFactory {} })
            synchronized(this) {
                check(activeLease == null) { "A Windows network service lease is already connected" }
                activeLease = lease
            }
            guard?.started(request.leaseId)
            return BrokerHevProcessHandle(lease, guard)
        } catch (failure: Throwable) {
            retireFailedPipe(connection, failure)
            throw RouteConfigurationException("Windows network service could not start HEV", failure)
        }
    }

    internal fun newAutoGuard(): WindowsAutoGuard = WindowsAutoGuard(
        WindowsBrokerAutoGuard({ pipeFactory {} }) { id ->
            synchronized(this) { activeLease?.takeIf { it.leaseId == id } }
        },
    )

    internal fun permitWarpTelegramFlow(flow: WindowsEgressGuard.WarpTelegramFlow): AutoCloseable {
        val lease = activeLease ?: throw IllegalStateException("No Windows route lease is connected to the service")
        return lease.permitWarpTelegramFlow(flow)
    }

    /** Captures one HEV lease, so a replacement lease cannot satisfy a later recheck. */
    internal fun captureHevLeaseVerifier(expectedInterfaceName: String): () -> String {
        val lease = checkNotNull(activeLease) { "No Windows HEV service lease is active" }
        return { lease.verify(WindowsVerifiedLeaseKind.HEV, expectedInterfaceName) }
    }

    fun healthCheck() = healthCheck(UUID.randomUUID()) {}

    /** Authenticated transport check; stage names and request ID link the trace to the service journal. */
    internal fun healthCheck(requestId: UUID, onStage: (String) -> Unit) {
        val reportStage: (String) -> Unit = { stage -> runCatching { onStage(stage) } }
        val active = activeLease
        if (active != null) {
            active.checkBrokerHealth(reportStage)
            return
        }
        check(!packetStarting && !networkStarting) { "Windows network service startup is in progress" }
        val packet = activePacket
        if (packet != null) {
            packet.healthCheck()
            return
        }
        checkBrokerHealth(requestId, reportStage, pipeFactory)
    }

    internal class BrokerLease(
        private val client: WindowsNetworkBrokerClient,
        connection: WindowsBrokerPipe,
        leaseId: UUID,
        warpEgressOnly: Boolean = false,
        reconnect: () -> WindowsBrokerPipe = { PipeConnection.open() },
    ) : WindowsBrokerLease(connection, leaseId, warpEgressOnly, reconnect) {
        override fun isCurrent(): Boolean = client.activeLease === this

        override fun unregister() {
            synchronized(client) {
                if (client.activeLease === this) client.activeLease = null
            }
        }
    }

    internal class BrokerHevProcessHandle(
        private val lease: BrokerLease,
        private val guard: WindowsAutoGuard? = null,
    ) : HevProcessHandle {
        private val exit = CompletableFuture<Int>()
        private val stateLock = Any()
        private var stopping = false
        private var outcomeClaimed = false
        private val poller = Executors.newSingleThreadScheduledExecutor { task ->
            Thread(task, "ozero-windows-hev-status").apply { isDaemon = true }
        }
        private val poll: ScheduledFuture<*> = poller.scheduleWithFixedDelay(
            ::pollExit,
            250,
            250,
            TimeUnit.MILLISECONDS,
        )
        override val onExit: CompletionStage<Int> = exit
        override val ownsRoutePlan: Boolean = true

        private fun pollExit() {
            synchronized(stateLock) { if (stopping || outcomeClaimed) return }
            try {
                val status = lease.healthCheck().processExitCode
                if (status != null && claimPollOutcome()) {
                    poll.cancel(false)
                    poller.shutdown()
                    exit.complete(status)
                }
            } catch (failure: Throwable) {
                recordHealthFailure(failure)
            }
        }

        internal fun recordHealthFailure(failure: Throwable) {
            if (claimPollOutcome()) {
                poll.cancel(false)
                poller.shutdown()
                exit.completeExceptionally(failure)
            }
        }

        private fun claimPollOutcome(): Boolean = synchronized(stateLock) {
            if (stopping || outcomeClaimed) return@synchronized false
            outcomeClaimed = true
            true
        }

        override fun isAlive(): Boolean = !exit.isDone && lease.healthCheck().processExitCode == null

        override fun awaitExit(timeoutMillis: Long): Boolean {
            require(timeoutMillis >= 0L)
            return try {
                exit.get(timeoutMillis, TimeUnit.MILLISECONDS)
                true
            } catch (_: TimeoutException) {
                false
            } catch (failure: ExecutionException) {
                throw IllegalStateException("Windows service HEV status failed", failure.cause)
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                throw IllegalStateException("Interrupted while waiting for service HEV", interrupted)
            }
        }

        override fun exitCodeOrNull(): Int? {
            if (!exit.isDone) return null
            return try {
                exit.getNow(null)
            } catch (failure: java.util.concurrent.CompletionException) {
                throw IllegalStateException("Windows service HEV status failed", failure.cause)
            }
        }

        override fun close() {
            synchronized(stateLock) { stopping = true }
            poll.cancel(false)
            poller.shutdown()
            if (guard != null) guard.closeHev(lease.leaseId) else lease.close()
            val publish = synchronized(stateLock) {
                if (outcomeClaimed) return@synchronized false
                outcomeClaimed = true
                true
            }
            if (publish) exit.complete(0)
        }
    }

    companion object {
        val shared = WindowsNetworkBrokerClient()

        internal fun isTrustedServiceIdentity(
            pipeServerPid: Int,
            servicePid: Int,
            serviceState: Int,
            serviceCommand: String,
            expectedCommand: String,
        ): Boolean =
            pipeServerPid > 0 &&
                servicePid == pipeServerPid &&
                serviceState == 4 &&
                serviceCommand.equals(expectedCommand, ignoreCase = true)
    }

    internal class PipeConnection private constructor(
        connection: WindowsBrokerPipeConnection,
    ) : WindowsBrokerControlPipe by connection {
        companion object {
            fun open(onStage: (String) -> Unit = {}): PipeConnection = open(Api(), onStage)

            internal fun open(
                api: Api,
                onStage: (String) -> Unit = {},
                requireWindows: Boolean = true,
            ): PipeConnection = PipeConnection(WindowsBrokerPipeConnection.open(api, onStage, requireWindows))

            internal fun openPacket(leaseId: UUID): WindowsPacketClientChannel = openPacket(Api(), leaseId)

            internal fun openPacket(
                api: Api,
                leaseId: UUID,
                requireWindows: Boolean = true,
            ): WindowsPacketClientChannel = WindowsBrokerPipeConnection.openPacket(api, leaseId, requireWindows)

            internal fun openDirect(flowId: UUID): WindowsPacketClientChannel =
                WindowsBrokerPipeConnection.openDirect(flowId)
        }
    }

    internal class WindowsWarpBrokerSession(
        val interfaceName: String,
        private val lease: AutoCloseable,
        private val verifyLease: () -> String = {
            throw IllegalStateException("Windows WARP lease verification is unavailable")
        },
        private val checkLease: () -> Unit = {},
    ) : AutoCloseable {
        private val exit = CompletableFuture<Int>()
        private var poll: ScheduledFuture<*>? = null

        fun verifyWarpLease(): String = verifyLease()

        @Synchronized
        fun observeExit(executor: ScheduledExecutorService): CompletionStage<Int> {
            if (poll == null && !exit.isDone) {
                poll = executor.scheduleWithFixedDelay(::pollLease, 1, 1, TimeUnit.SECONDS)
            }
            return exit
        }

        private fun pollLease() {
            try {
                checkLease()
            } catch (failure: Throwable) {
                synchronized(this) { poll?.cancel(false) }
                exit.completeExceptionally(failure)
            }
        }

        override fun close() {
            synchronized(this) { poll?.cancel(false) }
            lease.close()
            exit.complete(0)
        }
    }

    internal open class Api(
        nativeCalls: WindowsNetworkServiceNativeCalls = JnaWindowsNetworkServiceNativeCalls(),
        programFilesPath: () -> String? = { System.getenv("ProgramFiles") },
    ) : WindowsBrokerNativeApi(nativeCalls, programFilesPath)
}
